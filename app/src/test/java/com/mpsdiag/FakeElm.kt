package com.mpsdiag

import com.mpsdiag.transport.Transport

/**
 * Simulated ELM327 + vehicle, for testing the protocol code without a car.
 *
 * [ecu] receives (request CAN id, request bytes) and returns the reply messages the module
 * would send (unframed payloads), or null for silence. If the first reply is a
 * "response pending" (7F xx 78), only the pending replies are printed for the command. The
 * rest arrive afterwards, without a new request, as the adapter would deliver them to a passive
 * read: they follow the prompt and are closed by a second prompt.
 *
 * [frameFilter] rewrites the frame lines of each reply (drop, renumber or corrupt frames), so
 * tests can model a lost or out-of-order consecutive frame.
 *
 * Adapter timing (ATAT/ATST) is accepted but not modelled.
 */
class FakeElm(private val ecu: (Int, ByteArray) -> List<ByteArray>?) : Transport() {

    override val displayName = "Fake ELM327"

    /** See the class comment. Set after construction, e.g. `fake.frameFilter = { ... }`. */
    var frameFilter: (List<String>) -> List<String> = { it }

    /**
     * When true, the final reply follows the pending frame in the same command output (as the
     * adapter did with ATAT0/ATSTFF), instead of arriving after the prompt.
     */
    var inlineFinal: Boolean = false

    /** Diagnostic requests seen, as "TX: HEX" (e.g. "7E0: 3050 07FF"). */
    val requests = mutableListOf<String>()

    private var echo = true
    private var headers = false
    private var tx = 0x7DF
    private var rx = 0x7E8
    private val line = StringBuilder()

    override fun open() {
        isOpen = true
    }

    override fun close() {
        signalClosed()
    }

    override fun write(data: ByteArray) {
        for (b in data) {
            val c = b.toInt().toChar()
            if (c == '\r') {
                handle(line.toString())
                line.setLength(0)
            } else {
                line.append(c)
            }
        }
    }

    private fun send(s: String) {
        incoming.offer(s.toByteArray(Charsets.US_ASCII))
    }

    private fun handle(raw: String) {
        val cmd = raw.replace(" ", "").uppercase()
        val out = StringBuilder()
        var later = ""
        if (echo) out.append(raw).append('\r')
        when {
            cmd == "ATZ" -> {
                echo = true
                headers = false
                out.append("\r\rELM327 v1.5\r")
            }
            cmd == "ATE0" -> { echo = false; out.append("OK\r") }
            cmd == "ATI" -> out.append("ELM327 v1.5\r")
            cmd == "ATRV" -> out.append("12.6V\r")
            cmd == "ATH1" -> { headers = true; out.append("OK\r") }
            cmd.startsWith("ATSH") -> { tx = cmd.substring(4).toInt(16); out.append("OK\r") }
            cmd.startsWith("ATCRA") -> { rx = cmd.substring(5).toInt(16); out.append("OK\r") }
            cmd.startsWith("AT") -> out.append("OK\r")
            else -> {
                val req = ByteArray(cmd.length / 2) { cmd.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                requests += "%03X: %s".format(tx, cmd)
                val replies = ecu(tx, req)
                if (replies == null || replies.isEmpty()) {
                    out.append("NO DATA\r")
                } else {
                    val pending = replies.takeWhile { isPending(it) }
                    val split = pending.isNotEmpty() && !inlineFinal
                    val shown = if (split) pending else replies
                    if (split) {
                        later = replies.drop(pending.size).joinToString("") { lines(it) } + "\r>"
                    }
                    shown.forEach { out.append(lines(it)) }
                }
            }
        }
        out.append("\r>")
        send(out.toString())
        if (later.isNotEmpty()) send(later)
    }

    private fun isPending(msg: ByteArray) = msg.size == 3 && msg[0] == 0x7F.toByte() && msg[2] == 0x78.toByte()

    /** Frame lines for one message, after [frameFilter], each terminated by CR. */
    private fun lines(msg: ByteArray): String = frameFilter(frameLines(msg)).joinToString("") { "$it\r" }

    /** Formats one message as ISO-TP frames the way an ELM327 prints them with headers on. */
    private fun frameLines(msg: ByteArray): List<String> {
        val hex = { bytes: List<Byte> -> bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) } }
        val id = "%03X".format(rx)
        if (msg.size <= 7) {
            val padded = msg.toList() + List(7 - msg.size) { 0xAA.toByte() }
            return listOf("$id %02X %s".format(msg.size, hex(padded)))
        }
        val result = mutableListOf("$id 1%X %02X %s".format(msg.size shr 8, msg.size and 0xFF, hex(msg.take(6))))
        var seq = 1
        var i = 6
        while (i < msg.size) {
            val chunk = msg.drop(i).take(7)
            val padded = chunk + List(7 - chunk.size) { 0xFF.toByte() }
            result += "$id 2%X %s".format(seq and 0x0F, hex(padded))
            seq++
            i += 7
        }
        return result
    }
}

fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
