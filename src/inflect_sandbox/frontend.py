"""Text -> phoneme id frontend.

The text->IPA step is delegated to the *upstream* frontend shipped in the model repo
(`inflect_vits_frontend.run_vits_frontend`), because it is bound to a specific eSpeak-ng
build plus a hand-tuned override table. Reimplementing it would silently drift and produce
subtly wrong audio, so we import it verbatim and only own the steps after it.

Everything below the phonemization boundary (symbol table, blank interleaving, sentence
chunking, boundary pauses) is implemented here and is the specification the Android port
in `android/` must match. See `docs/TENSOR_CONTRACT.md`.
"""

from __future__ import annotations

import logging
import re
import sys
from functools import lru_cache
from pathlib import Path

import numpy as np

logger = logging.getLogger(__name__)

MODELS_DIR = Path(__file__).resolve().parents[2] / "models"
DEFAULT_VARIANT = "micro"
VARIANTS = ("micro", "nano")

# Upstream frontend modules live under models/micro/ (shared by both graph variants).
FRONTEND_ROOT = MODELS_DIR / DEFAULT_VARIANT
# Back-compat alias: callers that only need the frontend still point at micro.
MODELS_ROOT = FRONTEND_ROOT

SAMPLE_RATE = 24_000


def variant_root(variant: str = DEFAULT_VARIANT) -> Path:
    """Return models/<variant>/ for ONNX graphs and upstream parity scripts."""
    if variant not in VARIANTS:
        raise ValueError(f"unknown model variant {variant!r}; expected one of {VARIANTS}")
    return MODELS_DIR / variant

# Pause inserted after a chunk, keyed by its final punctuation mark (seconds).
BOUNDARY_PAUSES = {
    "?": 0.20,
    "!": 0.18,
    ".": 0.15,
    ";": 0.12,
    ":": 0.10,
    ",": 0.07,
}
DEFAULT_PAUSE = 0.06
LEGACY_BOUNDARY_PAUSES = {
    "?": 0.28,
    "!": 0.24,
    ".": 0.22,
    ";": 0.16,
    ":": 0.13,
    ",": 0.09,
}
LEGACY_DEFAULT_PAUSE = 0.08

_SENTENCE_SPLIT = re.compile(r"(?<=[.!?;:])\s+")
_PROTECTED_DOT = "\uF000"
# Private-use stand-ins so upstream normalize_text cannot turn brackets into commas
# before span-aware chunking. Restored per chunk before phonemize.
_BRACKET_MAP = {
    "(": "\uF001",
    ")": "\uF002",
    "[": "\uF003",
    "]": "\uF004",
    "{": "\uF005",
    "}": "\uF006",
}
_BRACKET_RESTORE = {value: key for key, value in _BRACKET_MAP.items()}
_ABBREVIATION_DOT = re.compile(
    r"\b(?:dr|mr|mrs|ms|prof|st|vs|etc|e\.g|i\.e)\.",
    re.IGNORECASE,
)
_INITIALISM_DOT = re.compile(r"\b(?:[A-Za-z]\.){2,}")

# Money shape matches TextNormalizer / upstream: $digits with optional cents.
_MONEY_DOLLAR = re.compile(r"\$(\d[\d,]*(?:\.\d{1,2})?)")
_PROTECTED_MONEY = "\uF010"

_DISPLAY_DOLLAR = re.compile(r"\$\$(.+?)\$\$", re.DOTALL)
_INLINE_DOLLAR = re.compile(r"(?<!\$)\$(?!\$)(.+?)\$(?!\$)", re.DOTALL)
_DISPLAY_PAREN = re.compile(r"\\\[(.+?)\\\]", re.DOTALL)
_INLINE_PAREN = re.compile(r"\\\((.+?)\\\)", re.DOTALL)
_FRAC = re.compile(r"\\frac\s*\{([^{}]*)\}\s*\{([^{}]*)\}")
_SUP_BRACE = re.compile(r"(\w)\^\{([^{}]+)\}")
_SUP_PLAIN = re.compile(r"(\w)\^(\w)")
_SUB_BRACE = re.compile(r"(\w)_\{([^{}]+)\}")
_SUB_PLAIN = re.compile(r"(\w)_(\w)")
_LATEX_CMD_ARG = re.compile(r"\\[A-Za-z]+\s*\{([^{}]*)\}")
_LATEX_CMD = re.compile(r"\\[A-Za-z]+")
_LEFTOVER_MATH_MARKUP = re.compile(r"[\\$^_]+")

_UNICODE_MATH = str.maketrans(
    {
        "²": " squared",
        "³": " cubed",
        "±": " plus or minus ",
        "≤": " less than or equal to ",
        "≥": " greater than or equal to ",
        "×": " times ",
        "÷": " divided by ",
        "∞": " infinity ",
        "−": "-",
        "·": " times ",
    }
)

_ORDINAL_POWERS = {
    "0": "to the zero",
    "1": "to the one",
    "2": "squared",
    "3": "cubed",
}


def rewrite_math(text: str) -> str:
    """Speak simple math / LaTeX where practical; soft-strip the rest.

    Money ``$12.34`` is protected so upstream number expansion still runs. Display
    blocks with no speakable rewrite become the word ``equation``.
    """
    if not text:
        return text

    money_slots: list[str] = []

    def _stash_money(match: re.Match[str]) -> str:
        money_slots.append(match.group(0))
        return f"{_PROTECTED_MONEY}{len(money_slots) - 1}{_PROTECTED_MONEY}"

    result = _MONEY_DOLLAR.sub(_stash_money, text)

    def _rewrite_body(body: str) -> str:
        spoken = _speak_math_body(body)
        return spoken if spoken.strip() else ""

    def _rewrite_display(match: re.Match[str]) -> str:
        spoken = _rewrite_body(match.group(1))
        return spoken if spoken else "equation"

    result = _DISPLAY_DOLLAR.sub(_rewrite_display, result)
    result = _DISPLAY_PAREN.sub(_rewrite_display, result)
    result = _INLINE_DOLLAR.sub(lambda m: _rewrite_body(m.group(1)), result)
    result = _INLINE_PAREN.sub(lambda m: _rewrite_body(m.group(1)), result)

    # Bare markup outside delimiters (still common in prose).
    result = _speak_math_body(result)
    result = _soft_strip_math(result)

    for index, original in enumerate(money_slots):
        result = result.replace(f"{_PROTECTED_MONEY}{index}{_PROTECTED_MONEY}", original)
    return re.sub(r" {2,}", " ", result).strip()


def _power_words(exponent: str) -> str:
    cleaned = exponent.strip()
    return _ORDINAL_POWERS.get(cleaned, f"to the {cleaned}")


def _speak_math_body(body: str) -> str:
    text = body.translate(_UNICODE_MATH)
    text = _FRAC.sub(lambda m: f"{m.group(1).strip()} over {m.group(2).strip()}", text)
    text = _SUP_BRACE.sub(lambda m: f"{m.group(1)} {_power_words(m.group(2))}", text)
    text = _SUP_PLAIN.sub(lambda m: f"{m.group(1)} {_power_words(m.group(2))}", text)
    text = _SUB_BRACE.sub(lambda m: f"{m.group(1)} sub {m.group(2).strip()}", text)
    text = _SUB_PLAIN.sub(lambda m: f"{m.group(1)} sub {m.group(2)}", text)
    return text


def _soft_strip_math(text: str) -> str:
    result = _LATEX_CMD_ARG.sub(lambda m: m.group(1), text)
    result = _LATEX_CMD.sub(" ", result)
    result = _LEFTOVER_MATH_MARKUP.sub(" ", result)
    return re.sub(r" {2,}", " ", result).strip()


def protect_brackets(text: str) -> str:
    """Swap ``()[]{}`` for private-use marks so normalize cannot turn them into commas."""
    out = []
    for char in text:
        out.append(_BRACKET_MAP.get(char, char))
    return "".join(out)


def restore_brackets(text: str) -> str:
    out = []
    for char in text:
        out.append(_BRACKET_RESTORE.get(char, char))
    return "".join(out)


def normalize_for_chunking(text: str) -> str:
    """Math rewrite → protect brackets → upstream normalize (money/dates kept honest)."""
    _install_upstream_path()
    from inflect_nano_v2_frontend import normalize_text  # noqa: PLC0415

    prepared = protect_brackets(rewrite_math(text))
    return normalize_text(prepared)


def _nobreak_intervals(text: str) -> list[tuple[int, int]]:
    """Inclusive-exclusive [start, end) ranges that must not host a chunk cut."""
    intervals: list[tuple[int, int]] = []
    n = len(text)

    def _pairs(open_ch: str, close_ch: str) -> None:
        depth = 0
        start = -1
        for index, char in enumerate(text):
            if char == open_ch:
                if depth == 0:
                    start = index
                depth += 1
            elif char == close_ch and depth:
                depth -= 1
                if depth == 0 and start >= 0:
                    intervals.append((start, index + 1))
                    start = -1

    _pairs("(", ")")
    _pairs("[", "]")
    _pairs("{", "}")
    _pairs(_BRACKET_MAP["("], _BRACKET_MAP[")"])
    _pairs(_BRACKET_MAP["["], _BRACKET_MAP["]"])
    _pairs(_BRACKET_MAP["{"], _BRACKET_MAP["}"])

    # Double quotes and guillemets (not apostrophes).
    i = 0
    while i < n:
        char = text[i]
        if char == '"':
            close = text.find('"', i + 1)
            if close < 0:
                break
            intervals.append((i, close + 1))
            i = close + 1
            continue
        if char == "«":
            close = text.find("»", i + 1)
            if close < 0:
                break
            intervals.append((i, close + 1))
            i = close + 1
            continue
        i += 1
    return intervals


def _inside_nobreak(index: int, intervals: list[tuple[int, int]]) -> bool:
    # Cut *after* a closing delimiter (index == end) is allowed; interior is not.
    return any(start < index < end for start, end in intervals)


def _find_split_at(remaining: str, current_limit: int) -> int:
    """Prefer exterior punctuation/space; then a cut just after a closing span."""
    window_end = min(len(remaining), current_limit + 1)
    search = remaining[:window_end]
    intervals = _nobreak_intervals(remaining)
    half = current_limit // 2

    def _last_mark(marks: tuple[str, ...], *, allow_interior: bool) -> int:
        best = -1
        for mark in marks:
            pos = search.rfind(mark)
            while pos >= half:
                cut = pos + 1 if mark != " " else pos
                interior = _inside_nobreak(cut, intervals) or (
                    mark != " " and _inside_nobreak(pos, intervals)
                )
                if allow_interior or not interior:
                    best = max(best, cut if mark != " " else pos)
                    break
                pos = search.rfind(mark, 0, pos)
        return best

    best_punct = _last_mark((",", ";", ":"), allow_interior=False)
    if best_punct >= half:
        return best_punct

    # Prefer landing just after a closing delimiter in the second half of the window.
    closers = (
        ")",
        "]",
        "}",
        '"',
        "»",
        _BRACKET_MAP[")"],
        _BRACKET_MAP["]"],
        _BRACKET_MAP["}"],
    )
    best_close = -1
    for index in range(half, min(len(search), current_limit + 1)):
        if search[index] in closers and not _inside_nobreak(index + 1, intervals):
            best_close = index
    if best_close >= half:
        return best_close + 1

    space = _last_mark((" ",), allow_interior=False)
    if space >= half:
        return space

    # Oversized span: allow interior punctuation/space rather than mid-word.
    best_punct = _last_mark((",", ";", ":"), allow_interior=True)
    if best_punct >= half:
        return best_punct
    space = _last_mark((" ",), allow_interior=True)
    if space >= half:
        return space

    for index in range(min(current_limit, len(remaining)), half - 1, -1):
        if not _inside_nobreak(index, intervals):
            return index
    return min(current_limit, len(remaining))


def _install_upstream_path(models_root: Path = FRONTEND_ROOT) -> None:
    """Put the downloaded model repo on sys.path so its frontend modules import."""
    if not (models_root / "inflect_vits_frontend.py").exists():
        raise SystemExit(
            f"upstream frontend not found under {models_root} - run scripts/fetch_model.py first"
        )
    for entry in (models_root / "runtime", models_root):
        text = str(entry)
        if text not in sys.path:
            sys.path.insert(0, text)


@lru_cache(maxsize=1)
def symbol_table() -> list[str]:
    """The VITS symbol table: index in this list *is* the token id."""
    _install_upstream_path()
    from text.symbols import symbols  # noqa: PLC0415 - needs the sys.path above

    return list(symbols)


@lru_cache(maxsize=1)
def _symbol_to_id() -> dict[str, int]:
    return {symbol: index for index, symbol in enumerate(symbol_table())}


def text_to_phonemes(text: str) -> str:
    """Run the upstream normalizer + eSpeak-ng phonemizer. Returns an IPA string."""
    _install_upstream_path()
    from inflect_vits_frontend import run_vits_frontend  # noqa: PLC0415

    return run_vits_frontend(text).phoneme_text


def sanitize_phonemes(phoneme_text: str) -> tuple[str, list[str]]:
    """Drop phonemes the 178-symbol table cannot represent.

    eSpeak-ng emits a handful of characters the VITS symbol table never had, and in
    practice one of them is common: U+0303 COMBINING TILDE, the nasal vowel in French
    loanwords that ordinary English text is full of - "croissant", "blanc",
    "denouement", "Provence". Because the mark trails its base vowel, dropping it leaves
    `ɑ̃` as `ɑ`, which is what an en-US voice approximates anyway.

    The alternative - what this used to do - was to raise and fail the *entire*
    utterance over one character, so a single "croissant" silenced a whole paragraph.

    Returns the sanitized text plus the characters that were dropped, so callers can
    log them. Android's `PhonemeTokenizer.sanitize` must stay identical to this.
    """
    symbol_to_id = _symbol_to_id()
    kept = [c for c in phoneme_text if c in symbol_to_id]
    dropped = sorted({c for c in phoneme_text if c not in symbol_to_id})
    return "".join(kept), dropped


def phonemes_to_tokens(phoneme_text: str) -> np.ndarray:
    """Map IPA characters to ids and interleave the blank id 0 (`add_blank: true`).

    Result is shaped [1, 2 * len(phonemes) + 1] as `duration.onnx` expects for `tokens`.
    Unrepresentable characters are dropped rather than raising; see [sanitize_phonemes].
    """
    symbol_to_id = _symbol_to_id()
    sanitized, dropped = sanitize_phonemes(phoneme_text)
    if dropped:
        logger.warning(
            "dropped %d phoneme(s) outside the symbol table: %r", len(dropped), dropped
        )

    sequence = [symbol_to_id[symbol] for symbol in sanitized]
    if not sequence:
        raise ValueError("The text frontend produced no speakable tokens.")

    with_blanks = np.zeros(len(sequence) * 2 + 1, dtype=np.int64)
    with_blanks[1::2] = sequence
    return with_blanks[None, :]


# Longest subsequent chunk handed to the graphs. The first emitted chunk additionally
# obeys FIRST_CHUNK_LIMIT so time-to-first-audio stays bounded on long / expanded lines.
CHUNK_LIMIT = 280
FIRST_CHUNK_LIMIT = 96


_PROTECTED_SENTENCE = {
    ".": "\uF020",
    "!": "\uF021",
    "?": "\uF022",
    ";": "\uF023",
    ":": "\uF024",
}
_RESTORE_SENTENCE = {value: key for key, value in _PROTECTED_SENTENCE.items()}


def _protect_span_terminators(text: str) -> str:
    """Hide .!?;: inside quotes/brackets so sentence splitting cannot cut mid-aside."""
    intervals = _nobreak_intervals(text)
    if not intervals:
        return text
    chars = list(text)
    for start, end in intervals:
        for index in range(start + 1, end - 1):
            replacement = _PROTECTED_SENTENCE.get(chars[index])
            if replacement is not None:
                chars[index] = replacement
    return "".join(chars)


def _restore_span_terminators(text: str) -> str:
    for mark, original in _RESTORE_SENTENCE.items():
        text = text.replace(mark, original)
    return text


def split_text(
    text: str,
    limit: int = CHUNK_LIMIT,
    first_chunk_limit: int = FIRST_CHUNK_LIMIT,
    *,
    enhanced: bool = True,
) -> list[str]:
    """Split into synthesis chunks: sentence-first, then on punctuation, then whitespace.

    The first emitted chunk uses ``first_chunk_limit``; later chunks use ``limit``. Decode
    cost scales with length and gates TTFA, so the opening piece stays short while later
    pieces keep the larger throughput-oriented budget once playback has started.

    Cuts avoid the interior of ``"…"``, ``«…»``, and ``()[]{}`` (including protected
    private-use brackets left by ``normalize_for_chunking``).
    """
    normalized = " ".join(text.split())
    if not normalized:
        return []
    if enhanced:
        protected = _protect_sentence_dots(normalized)
        protected = _protect_span_terminators(protected)
        sentences = [
            _restore_span_terminators(_restore_sentence_dots(part.strip()))
            for part in _SENTENCE_SPLIT.split(protected)
            if part.strip()
        ]
    else:
        sentences = [part.strip() for part in _SENTENCE_SPLIT.split(normalized) if part.strip()]

    chunks: list[str] = []
    for sentence in sentences or [normalized]:
        remaining = sentence
        while remaining:
            current_limit = first_chunk_limit if not chunks else limit
            if len(remaining) <= current_limit:
                chunks.append(remaining)
                break
            split_at = _find_split_at(remaining, current_limit)
            if split_at < current_limit // 2:
                split_at = min(current_limit, len(remaining))
            chunks.append(remaining[:split_at].strip())
            remaining = remaining[split_at:].strip()
    return chunks


def _protect_sentence_dots(text: str) -> str:
    """Protect period-style abbreviations before sentence splitting."""
    protected = text
    protected = _ABBREVIATION_DOT.sub(
        lambda match: match.group(0).replace(".", _PROTECTED_DOT), protected
    )
    protected = _INITIALISM_DOT.sub(
        lambda match: match.group(0).replace(".", _PROTECTED_DOT), protected
    )
    return protected


def _restore_sentence_dots(text: str) -> str:
    return text.replace(_PROTECTED_DOT, ".")


def boundary_pause_seconds(chunk: str, *, enhanced: bool = True) -> float:
    ending = chunk.rstrip()[-1:] if chunk.strip() else ""
    if enhanced:
        return BOUNDARY_PAUSES.get(ending, DEFAULT_PAUSE)
    return LEGACY_BOUNDARY_PAUSES.get(ending, LEGACY_DEFAULT_PAUSE)
