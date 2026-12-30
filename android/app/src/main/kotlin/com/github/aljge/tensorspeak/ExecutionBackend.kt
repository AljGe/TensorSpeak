package com.github.aljge.tensorspeak

/**
 * User-selectable ONNX Runtime backends. Defaults stay on the measured CPU path; the others
 * are opt-in experiments that can be faster or slower depending on the device.
 */
enum class ExecutionBackend(
    val id: String,
    val label: String,
    val provider: OrtProvider,
) {
    CPU("cpu", "CPU (default)", OrtProvider.CPU),
    XNNPACK("xnnpack", "Experimental · XNNPACK", OrtProvider.XNNPACK),
    NNAPI("nnapi", "Experimental · NNAPI", OrtProvider.NNAPI);

    companion object {
        val DEFAULT = CPU

        fun fromId(id: String?): ExecutionBackend =
            entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
