package salu.Kandoraq.miauterm.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.RejectedExecutionException
import java.nio.file.Files
import java.io.File
import salu.Kandoraq.miauterm.runtime.RootfsAccess

class TerminalSessionTest {

    private fun allocateWithoutConstructor(): TerminalSession {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val session = allocateInstance.invoke(unsafe, TerminalSession::class.java) as TerminalSession

        val execField = TerminalSession::class.java.getDeclaredField("writeExecutor")
        execField.isAccessible = true
        execField.set(
            session,
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "Test-PtyWriter").apply { isDaemon = true }
            }
        )
        setField(session, "destroyed", AtomicBoolean(false))
        setField(session, "startLatch", CountDownLatch(1))
        setField(session, "sharedAccessHeld", AtomicBoolean(false))
        return session
    }

    private fun setField(session: TerminalSession, name: String, value: Any) {
        TerminalSession::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(session, value)
        }
    }

    @Test
    fun invalidOrEscapingRestoreDirectoryFallsBackToAccountHome() {
        val session = allocateWithoutConstructor()
        val root = Files.createTempDirectory("miauterm-guest-path").toFile()
        val home = File(root, "home/user").apply { mkdirs() }
        val outside = Files.createTempDirectory("miauterm-outside").toFile()
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())

        assertEquals("/home/user", session.checkedGuestDirectory(root, "/does-not-exist", "/home/user"))
        assertEquals("/home/user", session.checkedGuestDirectory(root, "/escape", "/home/user"))
        assertEquals("/home/user", session.checkedGuestDirectory(root, "/home/user", "/home/user"))
        assertEquals("/", session.checkedGuestDirectory(root, "/does-not-exist", "/missing-home"))
        assertTrue(home.isDirectory)
    }

    @Test
    fun terminalExitReleasesTheSharedRootfsGate() {
        val session = allocateWithoutConstructor()
        assertTrue(RootfsAccess.acquireShared(1_000))
        setField(session, "sharedAccessHeld", AtomicBoolean(true))

        session.releaseRootfsSharedAccess()

        assertTrue("A backup or reset must proceed after a session exits", RootfsAccess.acquireExclusive(1_000))
        RootfsAccess.releaseExclusive()
    }

    @Test
    fun destroyKeepsRootfsGateUntilPtyReaperFinishes() {
        assertTrue(RootfsAccess.acquireShared(1_000))
        val waitStarted = CountDownLatch(1)
        val allowReap = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val worker = Thread {
            try {
                awaitPtyShutdownBeforeRelease(
                    waitForPty = {
                        waitStarted.countDown()
                        allowReap.await()
                    },
                    stopReader = {},
                    releaseRootfsAccess = { RootfsAccess.releaseShared() }
                )
            } finally {
                finished.countDown()
            }
        }.apply { start() }

        try {
            assertTrue(waitStarted.await(1, java.util.concurrent.TimeUnit.SECONDS))
            val resetAcquiredTooEarly = RootfsAccess.acquireExclusive(50)
            if (resetAcquiredTooEarly) RootfsAccess.releaseExclusive()
            assertFalse("Reset must remain blocked until the PTY is reaped", resetAcquiredTooEarly)
            allowReap.countDown()
            assertTrue(finished.await(1, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Reset may proceed after the PTY is reaped", RootfsAccess.acquireExclusive(1_000))
            RootfsAccess.releaseExclusive()
        } finally {
            allowReap.countDown()
            worker.join(1_000)
            if (worker.isAlive) RootfsAccess.releaseShared()
        }
    }

    @Test
    fun testIsRunningFieldIsVolatile() {
        val runningField = TerminalSession::class.java.getDeclaredField("isRunning")
        assertTrue(
            "isRunning must be @Volatile for thread-safe visibility across reader/writer/UI threads",
            Modifier.isVolatile(runningField.modifiers)
        )
    }

    @Test
    fun testWriteAfterDestroyDoesNotThrowRejectedExecutionException() {
        val session = allocateWithoutConstructor()
        val runningField = TerminalSession::class.java.getDeclaredField("isRunning")
        runningField.isAccessible = true
        runningField.setBoolean(session, true)

        session.destroy()
        assertFalse(session.isRunning)

        runningField.setBoolean(session, true)
        session.write("echo test\n".toByteArray(Charsets.UTF_8))

        val execField = TerminalSession::class.java.getDeclaredField("writeExecutor")
        execField.isAccessible = true
        val rejectingExecutor = java.lang.reflect.Proxy.newProxyInstance(
            ExecutorService::class.java.classLoader,
            arrayOf(ExecutorService::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "isShutdown" -> false
                "execute" -> throw RejectedExecutionException("Simulated shutdown race")
                "shutdownNow" -> emptyList<Runnable>()
                else -> null
            }
        } as ExecutorService
        execField.set(session, rejectingExecutor)

        session.write("echo race\n".toByteArray(Charsets.UTF_8))
        session.destroy()
        assertFalse(session.isRunning)
    }
}
