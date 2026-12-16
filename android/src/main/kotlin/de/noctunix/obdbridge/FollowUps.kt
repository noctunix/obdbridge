package de.noctunix.obdbridge

import java.io.ByteArrayOutputStream

/** Why [steps] cannot be run as a plan or one-shot batch because of its follow-up links, `null`
 * when they are fine: every [ObdStepMessage.followUpOf] must name the `signalId` of a step in
 * [steps] that is not itself a follow-up, which rules out unknown ids, self references and
 * chains, and a follow-up cannot be [ObdStepMessage.runOnce]. */
internal fun followUpProblem(steps: List<ObdStepMessage>): String? {
    val byId = steps.groupBy { it.signalId }
    for (step in steps) {
        val target = step.followUpOf ?: continue
        if (step.runOnce) return "step ${step.signalId} is both a follow-up and run-once"
        val named = byId[target]
        if (named == null) return "step ${step.signalId} is a follow-up of unknown step $target"
        if (named.any { it.followUpOf != null }) return "step ${step.signalId} is a follow-up of follow-up $target"
    }
    return null
}

/** [followUpProblem] for a batch of [ObdApi.enqueueOneShot], where [ObdStepMessage.runOnce] is
 * meaningless since every step already runs exactly once. */
internal fun oneShotBatchProblem(steps: List<ObdStepMessage>): String? {
    steps.firstOrNull { it.runOnce }?.let { return "step ${it.signalId} is run-once in a one-shot batch" }
    return followUpProblem(steps)
}

/** Whether [responseText] — the adapter's answer to [step]'s command, lines joined with `\n` —
 * holds a positive UDS response to that request with at least one payload byte after the echoed
 * identifier. The responder's frames are the lines starting with [ObdStepMessage.responseHeader]
 * (adapter headers on, raw ISO-TP frames); an answer without any such line is not positive.
 * `NO DATA`, a negative response, an interim `7F xx 78` alone, a multi-frame message missing a
 * frame and everything that does not parse are not positive. */
internal fun isPositiveReply(step: ObdStepMessage, responseText: String?): Boolean {
    val request = hexBytes(step.command) ?: return false
    val identifierLength = if (request.firstOrNull() == READ_DATA_BY_IDENTIFIER) 2 else 1
    if (request.size < 1 + identifierLength) return false
    val prefix = byteArrayOf((request[0] + POSITIVE_RESPONSE_OFFSET).toByte()) + request.copyOfRange(1, 1 + identifierLength)
    fun positive(message: ByteArray?) =
        message != null && message.size > prefix.size && message.copyOf(prefix.size).contentEquals(prefix)

    val lines = responseText.orEmpty().split('\n').map { line -> line.filterNot { it.isWhitespace() }.uppercase() }
    val header = step.responseHeader.filterNot { it.isWhitespace() }.uppercase()
    val framed = lines.filter { it.length > header.length && it.startsWith(header) }
    val frames = framed.map { hexBytes(it.substring(header.length)) ?: return false }
    return positive(reassemble(frames))
}

private const val READ_DATA_BY_IDENTIFIER: Byte = 0x22
private const val POSITIVE_RESPONSE_OFFSET = 0x40

private fun hexBytes(hex: String): ByteArray? {
    if (hex.isEmpty() || hex.length % 2 != 0 || !hex.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }) return null
    return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

/** The first complete message in [frames] (ISO 15765-2 single frame, or first frame plus
 * consecutive frames), skipping interim `7F xx 78` answers; `null` if none completes cleanly. */
private fun reassemble(frames: List<ByteArray>): ByteArray? {
    var message: ByteArrayOutputStream? = null
    var totalLength = 0
    var nextSequence = 1
    for (frame in frames) {
        if (frame.isEmpty()) return null
        val pci = frame[0].toInt() and 0xFF
        when (pci shr 4) {
            0 -> {
                if (message != null) return null
                val length = pci and 0x0F
                if (frame.size - 1 < length) return null
                val single = frame.copyOfRange(1, 1 + length)
                if (single.size >= 3 && single[0] == NEGATIVE_RESPONSE && single[2] == RESPONSE_PENDING) continue
                return single
            }
            1 -> {
                if (message != null || frame.size < 2) return null
                totalLength = ((pci and 0x0F) shl 8) or (frame[1].toInt() and 0xFF)
                if (totalLength < 8) return null
                message = ByteArrayOutputStream().apply { write(frame, 2, frame.size - 2) }
            }
            2 -> {
                val open = message ?: return null
                if ((pci and 0x0F) != (nextSequence and 0x0F)) return null
                nextSequence++
                open.write(frame, 1, frame.size - 1)
                if (open.size() >= totalLength) return open.toByteArray().copyOf(totalLength)
            }
            else -> return null
        }
    }
    return null
}

private const val NEGATIVE_RESPONSE: Byte = 0x7F
private const val RESPONSE_PENDING: Byte = 0x78
