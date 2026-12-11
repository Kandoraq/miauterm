package salu.Kandoraq.miauterm.emulator

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TerminalEngineFixesTest {

    private fun feed(emulator: TerminalEmulator, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        emulator.processInput(bytes, 0, bytes.size)
    }

    @Test
    fun legacyMouseBytesAreSingleBytesAboveAscii() {
        val emulator = TerminalEmulator(24, 120)
        val bytes = emulator.getMouseScrollBytes(isUp = true, col = 100, row = 1)
        assertArrayEquals(byteArrayOf(27, 91, 77, 96, 132.toByte(), 33), bytes)
    }

    @Test
    fun utf8MouseBytesEncodeCodepointsAsUtf8() {
        val emulator = TerminalEmulator(24, 120)
        emulator.isMouseUtf8 = true
        val bytes = emulator.getMouseScrollBytes(isUp = true, col = 100, row = 1)
        assertArrayEquals(byteArrayOf(27, 91, 77, 96, 0xC2.toByte(), 0x84.toByte(), 33), bytes)
    }

    @Test
    fun legacyMouseClickBytes() {
        val emulator = TerminalEmulator(24, 120)
        val bytes = emulator.getMouseClickBytes(button = 0, col = 95, row = 223)
        assertEquals(12, bytes.size)
        assertEquals(32.toByte(), bytes[3])
        assertEquals(127.toByte(), bytes[4])
        assertEquals(255.toByte(), bytes[5])
    }

    @Test
    fun colonSgrForUnhandledCodeDoesNotReset() {
        val emulator = TerminalEmulator(24, 80)
        feed(emulator, "\u001b[31m\u001b[58:2::255:0:0mX")
        assertEquals(TerminalColor.ANSI_COLORS[1], emulator.buffer.currentFg)
    }

    @Test
    fun insertLinesOutsideScrollRegionIsNoOp() {
        val emulator = TerminalEmulator(25, 10)
        feed(emulator, "\u001b[5;10r\u001b[21;1HZZZZ\u001b[L")
        assertEquals("ZZZZ", emulator.buffer.getVisibleRow(20, 0).getText())
    }

    @Test
    fun deleteLinesOutsideScrollRegionIsNoOp() {
        val emulator = TerminalEmulator(25, 10)
        feed(emulator, "\u001b[5;10r\u001b[21;1HZZZZ\u001b[M")
        assertEquals("ZZZZ", emulator.buffer.getVisibleRow(20, 0).getText())
    }

    @Test
    fun combiningMarkStaysAttachedToBaseCharacter() {
        val emulator = TerminalEmulator(24, 80)
        feed(emulator, "e\u0301x")
        assertEquals("e\u0301x", emulator.buffer.getVisibleRow(0, 0).getText())
    }

    @Test
    fun callbacksRunAfterEmulatorLockIsReleased() {
        val emulator = TerminalEmulator(24, 80)
        val probeAcquired = AtomicBoolean(false)
        val probeDone = CountDownLatch(1)
        emulator.onClipboardSet = {
            Thread {
                emulator.lock.lock()
                try {
                    probeAcquired.set(true)
                } finally {
                    emulator.lock.unlock()
                }
                probeDone.countDown()
            }.start()
        }
        val b64 = android.util.Base64.encodeToString("hello".toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        feed(emulator, "\u001b]52;c;$b64\u0007")
        assertTrue(probeDone.await(2, TimeUnit.SECONDS))
        assertTrue(probeAcquired.get())
    }
}
