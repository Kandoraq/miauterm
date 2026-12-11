package salu.Kandoraq.miauterm.emulator

import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class TerminalSgrRegressionTest {
    @Test
    fun colonRgbGroupKeepsItsLastColorWhenFollowedByAnotherSgrParameter() {
        val emulator = TerminalEmulator(rows = 2, cols = 20)
        val input = "\u001b[38:2::255:0:0;1mX".toByteArray()
        emulator.processInput(input, 0, input.size)

        assertEquals(Color.rgb(255, 0, 0), emulator.buffer.screen[0].fgColors[0])
        assertEquals(1, emulator.buffer.screen[0].styles[0].toInt())
    }

    @Test
    fun colonUnderlineStyleDoesNotExecuteItsSubparameterAsAReset() {
        val emulator = TerminalEmulator(rows = 2, cols = 20)
        val input = "\u001b[31m\u001b[4:0mX".toByteArray()
        emulator.processInput(input, 0, input.size)

        assertEquals(TerminalColor.ANSI_COLORS[1], emulator.buffer.screen[0].fgColors[0])
        assertEquals(0, emulator.buffer.screen[0].styles[0].toInt())
    }

    @Test
    fun underlineColorGroupDoesNotResetForegroundOrSkipFollowingBold() {
        val emulator = TerminalEmulator(rows = 2, cols = 20)
        val input = "\u001b[31m\u001b[58:2::255:0:0;1mX".toByteArray()
        emulator.processInput(input, 0, input.size)

        assertEquals(TerminalColor.ANSI_COLORS[1], emulator.buffer.screen[0].fgColors[0])
        assertEquals(1, emulator.buffer.screen[0].styles[0].toInt())
    }
}
