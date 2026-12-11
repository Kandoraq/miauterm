package salu.Kandoraq.miauterm.session

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class TerminalSessionStartupTest {
    @Test
    fun newlyCreatedSessionIsMarkedStartingBeforeExecutorBeginsIt() {
        val session = TerminalSession(ApplicationProvider.getApplicationContext(), 2, 20, 0, 0)

        assertTrue(session.isStarting)
        session.destroy()
        assertFalse(session.isStarting)
    }
}
