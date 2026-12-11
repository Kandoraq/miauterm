package salu.Kandoraq.miauterm.emulator

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalEmulatorTest {

    @Test
    fun colonRgbGroupDoesNotResetWhenFollowedByAnotherSgrParameter() {
        val emulator = TerminalEmulator(rows = 2, cols = 20)
        val input = "\u001b[38:2::255:0:0;1mX".toByteArray()
        emulator.processInput(input, 0, input.size)

        assertEquals(android.graphics.Color.rgb(255, 0, 0), emulator.buffer.screen[0].fgColors[0])
        assertEquals(1, emulator.buffer.screen[0].styles[0].toInt())
    }

    @Test
    fun colonUnderlineParameterDoesNotActAsSgrReset() {
        val emulator = TerminalEmulator(rows = 2, cols = 20)
        val input = "\u001b[31m\u001b[4:0mX".toByteArray()
        emulator.processInput(input, 0, input.size)

        assertEquals(TerminalColor.ANSI_COLORS[1], emulator.buffer.screen[0].fgColors[0])
    }

    @Test
    fun callbackFailureDoesNotDropLaterCallbacksOrScreenUpdate() {
        val emulator = TerminalEmulator(rows = 2, cols = 20)
        var response: String? = null
        var updates = 0
        emulator.onTitleChange = { throw IllegalStateException("listener failure") }
        emulator.onSendResponse = { response = it }
        emulator.onScreenUpdate = { updates++ }
        val input = "\u001b]0;title\u0007\u001b[5n".toByteArray()

        emulator.processInput(input, 0, input.size)

        assertEquals("\u001b[0n", response)
        assertEquals(1, updates)
    }

    @Test
    fun testLargeInputExceeding16KBIsFullyConsumedWithoutDroppingBytes() {
        val emulator = TerminalEmulator(rows = 5, cols = 80)

        val prefix = "A\r\n".repeat(7000)
        val marker = "FINAL_MARKER_OK"
        val payload = (prefix + marker).toByteArray(Charsets.UTF_8)

        emulator.processInput(payload, 0, payload.size)

        val currentRowText = emulator.buffer.screen[emulator.buffer.cursorRow].getText()
        assertEquals(marker, currentRowText)
    }

    @Test
    fun testSplitMultibyteUtf8FollowedByLargeChunkDoesNotCorruptBuffer() {
        val emulator = TerminalEmulator(rows = 5, cols = 80)

        val firstByte = byteArrayOf(0xC3.toByte())
        emulator.processInput(firstByte, 0, 1)

        val line70 = "B".repeat(70)
        val middle = "$line70\r\n".repeat(250).toByteArray(Charsets.UTF_8)
        val tail = "TAIL_OK".toByteArray(Charsets.UTF_8)
        val secondChunk = ByteArray(1 + middle.size + tail.size)
        secondChunk[0] = 0xA9.toByte()
        System.arraycopy(middle, 0, secondChunk, 1, middle.size)
        System.arraycopy(tail, 0, secondChunk, 1 + middle.size, tail.size)

        emulator.processInput(secondChunk, 0, secondChunk.size)

        val firstHistoryText = emulator.buffer.history.first.getText()
        assertEquals("é$line70", firstHistoryText)
        val lastRowText = emulator.buffer.screen[emulator.buffer.cursorRow].getText()
        assertEquals("TAIL_OK", lastRowText)
    }
}
