package com.mpsdiag.elm

import com.mpsdiag.transport.Transport
import java.io.IOException

/**
 * Talks to an ELM327 (or compatible) interpreter: sends a text command terminated by CR
 * and collects the reply up to the '>' prompt.
 */
class Elm327(private val transport: Transport) {

    /** Optional listener for a raw traffic log (shown on the Log screen). */
    var trafficListener: ((String) -> Unit)? = null

    var version: String = ""
        private set

    /**
     * Sends [cmd] and returns the reply lines (echo, blanks and the prompt removed).
     * Returns an empty list if nothing arrived before [timeoutMs].
     */
    @Throws(IOException::class)
    @Synchronized
    fun command(cmd: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): List<String> {
        transport.drain()
        log("> $cmd")
        transport.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) {
                log("< (timeout) ${sb.toString().trim()}")
                break
            }
            val b = transport.readByte(left)
            if (b < 0) continue
            if (b == '>'.code) break
            if (b != 0) sb.append(b.toChar())
        }
        val lines = sb.toString()
            .split('\r', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(cmd, ignoreCase = true) }
        if (lines.isNotEmpty()) log("< " + lines.joinToString(" | "))
        return lines
    }

    /**
     * Reads adapter output without sending anything, until [done] accepts a line, the prompt
     * '>' arrives, or [timeoutMs] passes. Returns the lines seen.
     *
     * Used to catch a module's final answer after it replied "response pending". Nothing is
     * written to the adapter, so the request is never repeated.
     */
    @Throws(IOException::class)
    @Synchronized
    fun collect(timeoutMs: Long, done: (String) -> Boolean): List<String> {
        val seen = mutableListOf<String>()
        val line = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val b = transport.readByte(deadline - System.currentTimeMillis())
            if (b < 0) continue
            if (b == '\r'.code || b == '\n'.code || b == '>'.code) {
                val l = line.toString().trim()
                line.setLength(0)
                if (l.isNotEmpty()) {
                    seen += l
                    log("< $l")
                    if (done(l)) return seen
                }
                if (b == '>'.code) return seen // adapter finished on its own
            } else if (b != 0) {
                line.append(b.toChar())
            }
        }
        return seen
    }

    /** Resets the interpreter and returns its identification string (e.g. "ELM327 v1.5"). */
    @Throws(IOException::class)
    fun reset(): String {
        val lines = command("ATZ", RESET_TIMEOUT_MS)
        version = lines.lastOrNull { it.contains("ELM", ignoreCase = true) } ?: lines.lastOrNull().orEmpty()
        return version
    }

    /** Sends an AT command that should answer "OK". Returns true if it did. */
    @Throws(IOException::class)
    fun at(cmd: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean =
        command(cmd, timeoutMs).any { it.equals("OK", ignoreCase = true) || it.startsWith("ELM", ignoreCase = true) }

    private fun log(s: String) {
        trafficListener?.invoke(s)
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 2_000L
        const val RESET_TIMEOUT_MS = 4_000L

        /** ELM status messages that mean "no usable answer". */
        val ERROR_REPLIES = listOf(
            "NO DATA", "?", "CAN ERROR", "BUS ERROR", "BUS BUSY", "UNABLE TO CONNECT",
            "STOPPED", "ERROR", "FB ERROR", "DATA ERROR", "BUFFER FULL", "<RX ERROR", "LV RESET",
        )
    }
}
