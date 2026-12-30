package com.github.aljge.tensorspeak

/**
 * Kotlin port of `rewrite_math` from
 * [frontend.py](../../../../../../../src/inflect_sandbox/frontend.py).
 *
 * Speaks simple LaTeX / unicode math where practical, soft-strips the rest. Money-shaped
 * `$12.34` is left alone so [TextNormalizer] can still expand it.
 */
internal object SpeakableMath {

    private const val PROTECTED_MONEY = '\uF010'

    private val MONEY_DOLLAR = Regex("\\$([0-9][0-9,]*(?:\\.[0-9]{1,2})?)")
    private val DISPLAY_DOLLAR = Regex("\\$\\$(.+?)\\$\\$", RegexOption.DOT_MATCHES_ALL)
    private val INLINE_DOLLAR = Regex("(?<!\\$)\\$(?!\\$)(.+?)\\$(?!\\$)", RegexOption.DOT_MATCHES_ALL)
    private val DISPLAY_PAREN = Regex("\\\\\\[(.+?)\\\\\\]", RegexOption.DOT_MATCHES_ALL)
    private val INLINE_PAREN = Regex("\\\\\\((.+?)\\\\\\)", RegexOption.DOT_MATCHES_ALL)
    private val FRAC = Regex("\\\\frac\\s*\\{([^{}]*)\\}\\s*\\{([^{}]*)\\}")
    private val SUP_BRACE = Regex("(\\w)\\^\\{([^{}]+)\\}")
    private val SUP_PLAIN = Regex("(\\w)\\^(\\w)")
    private val SUB_BRACE = Regex("(\\w)_\\{([^{}]+)\\}")
    private val SUB_PLAIN = Regex("(\\w)_(\\w)")
    private val LATEX_CMD_ARG = Regex("\\\\[A-Za-z]+\\s*\\{([^{}]*)\\}")
    private val LATEX_CMD = Regex("\\\\[A-Za-z]+")
    private val LEFTOVER_MATH_MARKUP = Regex("[\\\\\$_^]+")
    private val MULTI_SPACE = Regex(" {2,}")

    private val UNICODE_MATH = mapOf(
        '²' to " squared",
        '³' to " cubed",
        '±' to " plus or minus ",
        '≤' to " less than or equal to ",
        '≥' to " greater than or equal to ",
        '×' to " times ",
        '÷' to " divided by ",
        '∞' to " infinity ",
        '−' to "-",
        '·' to " times ",
    )

    private val ORDINAL_POWERS = mapOf(
        "0" to "to the zero",
        "1" to "to the one",
        "2" to "squared",
        "3" to "cubed",
    )

    fun rewrite(text: String): String {
        if (text.isEmpty()) return text
        val moneySlots = mutableListOf<String>()
        var result = MONEY_DOLLAR.replace(text) { match ->
            moneySlots.add(match.value)
            "$PROTECTED_MONEY${moneySlots.lastIndex}$PROTECTED_MONEY"
        }

        fun rewriteBody(body: String): String = softStrip(speakBody(body))

        fun rewriteDisplay(body: String): String {
            val spoken = rewriteBody(body)
            return spoken.ifBlank { "equation" }
        }

        result = DISPLAY_DOLLAR.replace(result) { rewriteDisplay(it.groupValues[1]) }
        result = DISPLAY_PAREN.replace(result) { rewriteDisplay(it.groupValues[1]) }
        result = INLINE_DOLLAR.replace(result) { rewriteBody(it.groupValues[1]) }
        result = INLINE_PAREN.replace(result) { rewriteBody(it.groupValues[1]) }
        result = softStrip(speakBody(result))

        moneySlots.forEachIndexed { index, original ->
            result = result.replace("$PROTECTED_MONEY$index$PROTECTED_MONEY", original)
        }
        return MULTI_SPACE.replace(result, " ").trim()
    }

    private fun powerWords(exponent: String): String {
        val cleaned = exponent.trim()
        return ORDINAL_POWERS[cleaned] ?: "to the $cleaned"
    }

    private fun speakBody(body: String): String {
        var text = buildString(body.length * 2) {
            for (char in body) {
                append(UNICODE_MATH[char] ?: char)
            }
        }
        text = FRAC.replace(text) { "${it.groupValues[1].trim()} over ${it.groupValues[2].trim()}" }
        text = SUP_BRACE.replace(text) { "${it.groupValues[1]} ${powerWords(it.groupValues[2])}" }
        text = SUP_PLAIN.replace(text) { "${it.groupValues[1]} ${powerWords(it.groupValues[2])}" }
        text = SUB_BRACE.replace(text) { "${it.groupValues[1]} sub ${it.groupValues[2].trim()}" }
        text = SUB_PLAIN.replace(text) { "${it.groupValues[1]} sub ${it.groupValues[2]}" }
        return text
    }

    private fun softStrip(text: String): String {
        var result = LATEX_CMD_ARG.replace(text) { it.groupValues[1] }
        result = LATEX_CMD.replace(result, " ")
        result = LEFTOVER_MATH_MARKUP.replace(result, " ")
        return MULTI_SPACE.replace(result, " ").trim()
    }
}
