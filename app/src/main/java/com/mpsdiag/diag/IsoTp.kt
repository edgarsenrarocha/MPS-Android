package com.mpsdiag.diag

/** Something went wrong while reassembling an ISO-TP message. */
sealed class IsoTpFault {
    /** A multi-frame message ended (or was abandoned) after [received] of [expected] bytes. */
    data class Incomplete(val expected: Int, val received: Int) : IsoTpFault()

    /** A consecutive frame carried the wrong sequence number. */
    data class SequenceError(val expected: Int, val got: Int) : IsoTpFault()

    /** A frame whose PCI makes no sense (for example a first frame shorter than 8 bytes). */
    data class InvalidFrame(val line: String) : IsoTpFault()
}

/**
 * Stateful ISO 15765-2 reassembly over ELM327 lines with headers on (`<CAN id> <PCI> <data…>`).
 *
 * Lines are fed in arrival order and the state survives between calls, so a message whose
 * consecutive frames arrive in a later read is still completed. Only frames from [responseId]
 * are used. Complete messages are kept in [messages]; problems are kept in [faults].
 */
class IsoTpReassembler(private val responseId: Int) {

    private val completed = mutableListOf<ByteArray>()
    private val problems = mutableListOf<IsoTpFault>()

    /** Complete messages, in arrival order. */
    val messages: List<ByteArray> get() = completed

    /** Faults seen so far (abandoned messages, sequence errors, invalid frames). */
    val faults: List<IsoTpFault> get() = problems

    private var buffer: ByteArray? = null
    private var expected = 0
    private var filled = 0
    private var nextSeq = 1

    /** The multi-frame message currently being received, if it has not completed yet. */
    val partial: IsoTpFault.Incomplete?
        get() = buffer?.let { IsoTpFault.Incomplete(expected, filled) }

    fun feed(line: String) {
        val tokens = line.trim().split(Regex("\\s+"))
        if (tokens.size < 2) return
        val id = tokens[0].toIntOrNull(16) ?: return
        if (id != responseId) return
        val data = tokens.drop(1).mapNotNull { t -> t.takeIf { it.length == 2 }?.toIntOrNull(16) }
        if (data.isEmpty()) return
        val pci = data[0]
        when (pci shr 4) {
            0x0 -> {
                abandonPartial()
                val len = pci and 0x0F
                if (len in 1..data.size - 1) {
                    completed += ByteArray(len) { data[1 + it].toByte() }
                }
            }
            0x1 -> {
                abandonPartial()
                if (data.size < 2) {
                    problems += IsoTpFault.InvalidFrame(line.trim())
                    return
                }
                val len = ((pci and 0x0F) shl 8) or data[1]
                if (len < 8) {
                    problems += IsoTpFault.InvalidFrame(line.trim())
                    return
                }
                expected = len
                buffer = ByteArray(len)
                filled = 0
                nextSeq = 1
                for (b in data.drop(2)) if (filled < expected) buffer!![filled++] = b.toByte()
            }
            0x2 -> {
                val buf = buffer ?: return // stray consecutive frame: nothing to attach it to
                val seq = pci and 0x0F
                if (seq != nextSeq) {
                    problems += IsoTpFault.SequenceError(nextSeq, seq)
                    buffer = null
                    return
                }
                nextSeq = (nextSeq + 1) and 0x0F
                for (b in data.drop(1)) if (filled < expected) buf[filled++] = b.toByte()
                if (filled >= expected) {
                    completed += buf
                    buffer = null
                }
            }
            else -> Unit // flow control (0x3) comes from us, not from the module
        }
    }

    fun feedAll(lines: List<String>) = lines.forEach(::feed)

    private fun abandonPartial() {
        if (buffer != null) {
            problems += IsoTpFault.Incomplete(expected, filled)
            buffer = null
        }
    }
}
