package com.mpsdiag.diag

import com.mpsdiag.elm.Elm327
import java.io.IOException

/** A module that answered with a negative response (7F xx NRC). */
class NegativeResponseException(val service: Int, val code: Int) :
    IOException("Module refused request %02X: %s".format(service, Nrc.describe(code)))

/**
 * No usable answer from the module. Plain instances mean the module stayed silent (ELM "NO DATA"),
 * which is what an absent module looks like. The subclasses below say why a reply was unusable;
 * [com.mpsdiag.ui.DtcActivity] and [Live] catch this base class, so they keep working.
 */
open class NoResponseException(message: String) : IOException(message)

/** The adapter itself did not answer, or reported a CAN / bus error. */
class AdapterTimeoutException(message: String) : NoResponseException(message)

/** A multi-frame reply started but did not finish: [received] of [expected] bytes arrived. */
class IncompleteResponseException(val expected: Int, val received: Int) :
    NoResponseException("Module reply incomplete (got $received of $expected bytes)")

/** A consecutive frame arrived with the wrong sequence number. */
class SequenceErrorException(val expected: Int, val got: Int) :
    NoResponseException("Module reply out of sequence (expected frame %X, got %X)".format(expected, got))

/** The module said "response pending" but no final answer arrived within [waitedMs]. */
class PendingTimeoutException(val waitedMs: Long) :
    NoResponseException("Module said 'busy' but gave no final answer within ${waitedMs / 1000} s")

/**
 * Diagnostic request/response over ISO 15765-4 CAN (11-bit, 500 kbit/s) through an ELM327.
 *
 * Headers are kept on (ATH1) so every reply line is "<CAN id> <PCI> <data...>", which lets us
 * reassemble multi-frame (ISO-TP) answers ourselves and ignore traffic from other modules.
 *
 * @param pendingTotalMs longest time to wait for a final answer after "response pending".
 */
class Diag(val elm: Elm327, private val pendingTotalMs: Long = PENDING_TIMEOUT_MS) {

    var target: Module? = null
        private set

    /** Adapter timing currently applied: true = the slow profile used by modules that need it. */
    private var slowTiming: Boolean? = null

    /** Resets and configures the adapter. Returns the adapter's identification string. */
    @Throws(IOException::class)
    fun initAdapter(): String {
        val version = elm.reset()
        if (version.isEmpty()) throw IOException("Adapter did not answer ATZ — is it an ELM327?")
        elm.at("ATE0")        // echo off
        elm.at("ATL0")        // no linefeeds
        elm.at("ATS1")        // spaces between bytes
        elm.at("ATH1")        // show CAN ids
        elm.at("ATD0")        // no DLC in replies
        elm.at("ATSP6")       // ISO 15765-4 CAN 11-bit 500k
        elm.at("ATAT1")       // adaptive timing
        elm.at("ATST80")      // wait up to ~0.5 s for a module to answer
        slowTiming = false
        target = null
        inSession.clear()
        return version
    }

    /**
     * Points the adapter at [module] (request id, reply filter, flow control and timing).
     * Modules with [Module.slowResponses] get ATAT0 + ATSTFF (fixed, longest reply wait).
     */
    @Throws(IOException::class)
    fun select(module: Module) {
        if (target == module) return
        applyTiming(module.slowResponses)
        val tx = "%03X".format(module.requestId)
        val rx = "%03X".format(module.responseId)
        elm.at("ATSH$tx")
        elm.at("ATCRA$rx")
        if (module.customFlowControl) {
            elm.at("ATFCSH$tx")
            elm.at("ATFCSD30080A") // flow control: clear to send, block size 8, 10 ms gap
            elm.at("ATFCSM1")      // use the flow control header/data set above
        } else {
            elm.at("ATFCSM0")      // ELM327 default flow control
        }
        target = module
    }

    private fun applyTiming(slow: Boolean) {
        if (slowTiming == slow) return
        if (slow) {
            elm.at("ATAT0")
            elm.at("ATSTFF")
        } else {
            elm.at("ATAT1")
            elm.at("ATST80")
        }
        slowTiming = slow
    }

    /**
     * Selects [module] and opens the Mitsubishi extended diagnostic session (10 92).
     * Generic OBD-II needs no session.
     */
    @Throws(IOException::class)
    fun open(module: Module) {
        if (module.obd) {
            leaveSessions()
            select(module)
            return
        }
        select(module)
        request(0x10, 0x92)
        if (module.requestId in EMISSION_IDS) inSession += module
    }

    /** Emission-related ECUs (7E0–7E7) we put in the Mitsubishi session; they ignore OBD-II there. */
    private val inSession = mutableSetOf<Module>()

    /**
     * Returns those ECUs to the default session (10 81) so generic OBD-II requests are
     * answered again. Errors are ignored: the session also ends by itself after a few seconds
     * without traffic.
     */
    private fun leaveSessions() {
        for (m in inSession.toList()) {
            try {
                select(m)
                request(0x10, 0x81)
            } catch (_: IOException) {
            }
        }
        inSession.clear()
    }

    /**
     * Sends a raw diagnostic request (service id first, e.g. 21 01) to the selected module and
     * returns the positive response payload (starting with service id + 0x40).
     *
     * The request is sent once. If the module answers "response pending" (7F xx 78) the adapter
     * is only asked to keep listening; the request is never re-sent, so routines are not started
     * twice.
     */
    @Throws(IOException::class)
    fun request(vararg bytes: Int, timeoutMs: Long = Elm327.DEFAULT_TIMEOUT_MS): ByteArray =
        request(ByteArray(bytes.size) { bytes[it].toByte() }, timeoutMs)

    @Throws(IOException::class)
    fun request(payload: ByteArray, timeoutMs: Long = Elm327.DEFAULT_TIMEOUT_MS): ByteArray {
        val module = target ?: throw IOException("No module selected")
        val sid = payload[0].toInt() and 0xFF
        val lines = elm.command(payload.toHex(" "), timeoutMs)
        val rx = IsoTpReassembler(module.responseId).apply { feedAll(lines) }

        rx.messages.lastOrNull { !it.isPending() }?.let { return check(sid, it) }
        if (rx.messages.any { it.isPending() }) return awaitFinal(sid, rx)
        throw silentFailure(rx, lines)
    }

    /** Waits (no transmit) for the final answer after a "response pending" reply. */
    private fun awaitFinal(sid: Int, rx: IsoTpReassembler): ByteArray {
        elm.collect(pendingTotalMs) { line ->
            rx.feed(line)
            rx.messages.any { !it.isPending() }
        }
        rx.messages.lastOrNull { !it.isPending() }?.let { return check(sid, it) }
        rx.partial?.let { throw IncompleteResponseException(it.expected, it.received) }
        rx.faults.lastOrNull()?.let { throw it.toException() }
        throw PendingTimeoutException(pendingTotalMs)
    }

    /** Why there was no usable answer to a request that got no "response pending". */
    private fun silentFailure(rx: IsoTpReassembler, lines: List<String>): IOException {
        rx.partial?.let { return IncompleteResponseException(it.expected, it.received) }
        rx.faults.firstOrNull()?.let { return it.toException() }
        if (lines.isEmpty()) return AdapterTimeoutException("Adapter did not reply to the request")
        val error = lines.firstOrNull { isElmError(it) && !it.contains("NO DATA", true) }
        if (error != null) return AdapterTimeoutException("Adapter reported $error")
        return NoResponseException("Module did not answer (NO DATA)")
    }

    private fun isElmError(line: String) = Elm327.ERROR_REPLIES.any { line.contains(it, true) }

    private fun IsoTpFault.toException(): IOException = when (this) {
        is IsoTpFault.Incomplete -> IncompleteResponseException(expected, received)
        is IsoTpFault.SequenceError -> SequenceErrorException(expected, got)
        is IsoTpFault.InvalidFrame -> NoResponseException("Invalid frame from module: $line")
    }

    private fun check(sid: Int, answer: ByteArray): ByteArray {
        if (answer.isNrc()) throw NegativeResponseException(sid, answer.nrcCode())
        if ((answer[0].toInt() and 0xFF) != sid + 0x40) {
            throw IOException("Unexpected reply ${answer.toHex()}")
        }
        return answer
    }

    private fun ByteArray.isPending() = isNrc() && nrcCode() == Nrc.RESPONSE_PENDING
    private fun ByteArray.isNrc() = size >= 3 && (this[0].toInt() and 0xFF) == 0x7F
    private fun ByteArray.nrcCode() = this[2].toInt() and 0xFF

    companion object {
        private val EMISSION_IDS = 0x7E0..0x7E7

        /** Longest wait for a final answer after "response pending" (bounded; never a resend). */
        const val PENDING_TIMEOUT_MS = 10_000L

        /**
         * Reassembles ISO-TP messages from ELM327 lines with headers on.
         * Only frames from [responseId] are used; each complete message is returned.
         */
        fun parse(lines: List<String>, responseId: Int): List<ByteArray> =
            IsoTpReassembler(responseId).apply { feedAll(lines) }.messages
    }
}

fun ByteArray.toHex(separator: String = ""): String = joinToString(separator) { "%02X".format(it.toInt() and 0xFF) }

/** Unsigned byte at [i]. */
fun ByteArray.u8(i: Int): Int = this[i].toInt() and 0xFF

/** Unsigned big-endian 16-bit value starting at [i]. */
fun ByteArray.u16(i: Int): Int = (u8(i) shl 8) or u8(i + 1)

/** Unsigned big-endian 24-bit value starting at [i]. */
fun ByteArray.u24(i: Int): Int = (u8(i) shl 16) or (u8(i + 1) shl 8) or u8(i + 2)
