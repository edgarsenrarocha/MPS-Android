package com.mpsdiag

import com.mpsdiag.diag.Diag
import com.mpsdiag.diag.Dtc
import com.mpsdiag.diag.DtcService
import com.mpsdiag.diag.IsoTpFault
import com.mpsdiag.diag.IsoTpReassembler
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SRS (0x51C) reply from a 2015 Outlander PHEV GG2W, answering `18 00 FF 00` after `7F 18 78`
 * with `ATAT0` + `ATSTFF` set. All frames are as the adapter printed them.
 */
object SrsFixture {
    const val FIRST_FRAME = "51C 10 0E 58 04 94 10 E0 94"
    const val CF1 = "51C 21 76 20 96 48 20 94 89"
    const val CF2 = "51C 22 20 FF FF FF FF FF FF"

    val PENDING = bytes(0x7F, 0x18, 0x78)

    /** 58 04 + four 3-byte DTC entries. */
    val MESSAGE = bytes(
        0x58, 0x04,
        0x94, 0x10, 0xE0,
        0x94, 0x76, 0x20,
        0x96, 0x48, 0x20,
        0x94, 0x89, 0x20,
    )

    val DTCS = listOf(
        Dtc("B1410", Dtc.Status.CURRENT),
        Dtc("B1476", Dtc.Status.PENDING),
        Dtc("B1648", Dtc.Status.PENDING),
        Dtc("B1489", Dtc.Status.PENDING),
    )
}

class IsoTpTest {

    private fun reassemble(vararg lines: String) = IsoTpReassembler(0x51C).apply { feedAll(lines.toList()) }

    @Test
    fun capturedReplyDecodesToTheFourCodes() {
        val r = reassemble(SrsFixture.FIRST_FRAME, SrsFixture.CF1, SrsFixture.CF2)
        assertEquals(1, r.messages.size)
        assertArrayEquals(SrsFixture.MESSAGE, r.messages.single())
        assertNull(r.partial)
        assertEquals(SrsFixture.DTCS, DtcService.parseKwp(r.messages.single()))
    }

    @Test
    fun consecutiveFramesMayArriveInLaterReads() {
        val r = IsoTpReassembler(0x51C)
        r.feed(SrsFixture.FIRST_FRAME)
        assertEquals(IsoTpFault.Incomplete(14, 6), r.partial)
        r.feed(SrsFixture.CF1)
        assertEquals(IsoTpFault.Incomplete(14, 13), r.partial)
        r.feed(SrsFixture.CF2)
        assertEquals(1, r.messages.size)
        assertNull(r.partial)
    }

    @Test
    fun missingConsecutiveFrameLeavesAnIncompleteMessage() {
        val r = reassemble(SrsFixture.FIRST_FRAME, SrsFixture.CF1)
        assertTrue(r.messages.isEmpty())
        assertEquals(IsoTpFault.Incomplete(14, 13), r.partial)
    }

    @Test
    fun outOfOrderConsecutiveFrameIsASequenceError() {
        val r = reassemble(SrsFixture.FIRST_FRAME, SrsFixture.CF2)
        assertTrue(r.messages.isEmpty())
        assertNull(r.partial)
        assertEquals(listOf<IsoTpFault>(IsoTpFault.SequenceError(1, 2)), r.faults)
    }

    @Test
    fun newFirstFrameAbandonsAPartialMessage() {
        val r = reassemble(SrsFixture.FIRST_FRAME, "51C 10 0E 58 04 94 10 E0 94")
        assertEquals(listOf<IsoTpFault>(IsoTpFault.Incomplete(14, 6)), r.faults)
    }

    @Test
    fun pendingReplyIsASingleFrameMessage() {
        val r = reassemble("51C 03 7F 18 78")
        assertEquals(1, r.messages.size)
        assertArrayEquals(SrsFixture.PENDING, r.messages.single())
    }

    @Test
    fun firstFrameShorterThanEightBytesIsInvalid() {
        val r = reassemble("51C 10 05 58 04 94 10 E0")
        assertTrue(r.messages.isEmpty())
        assertTrue(r.faults.single() is IsoTpFault.InvalidFrame)
    }

    @Test
    fun otherModulesAreIgnored() {
        val r = reassemble("6E0 10 0E 58 04 94 10 E0 94", SrsFixture.FIRST_FRAME)
        assertEquals(IsoTpFault.Incomplete(14, 6), r.partial)
    }

    @Test
    fun parseWrapperStillReturnsCompleteMessages() {
        val messages = Diag.parse(listOf(SrsFixture.FIRST_FRAME, SrsFixture.CF1, SrsFixture.CF2), 0x51C)
        assertEquals(1, messages.size)
    }
}
