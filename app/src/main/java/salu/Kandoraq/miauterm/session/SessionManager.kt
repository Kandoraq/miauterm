package salu.Kandoraq.miauterm.session

import android.content.Context

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.preference.PreferenceManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SessionManager(private val context: Context) {

    fun interface SessionListener {
        fun onSessionChanged(session: TerminalSession?)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<SessionListener>()

    val sessions = mutableListOf<TerminalSession>()
    @Volatile
    var currentSessionIndex = -1
        private set

    @Volatile
    private var restoring = false

    var onSessionChanged: ((TerminalSession?) -> Unit)? = null

    var store: SessionStore? = null

    private val saveExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Miauterm-SessionStore").apply { isDaemon = true }
    }

    private val startExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Miauterm-SessionStart").apply { isDaemon = true }
    }

    private val pendingSave = AtomicReference<(() -> Unit)?>(null)
    private val saveRunning = AtomicBoolean(false)
    private val saveGeneration = AtomicLong(0)

    private fun restoreEnabled() =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean(PREF_RESTORE_SESSIONS, true)

    fun saveState() {
        if (restoring) return
        val target = store ?: return
        val generation = saveGeneration.incrementAndGet()
        val snapshot: List<TerminalSession>
        val current: Int
        synchronized(sessions) {
            snapshot = ArrayList(sessions)
            current = currentSessionIndex
        }
        val saved = snapshot.map { SessionStore.Saved(it.currentDirectory(), it.transcript(), it.sessionName) }
        val state = SessionStore.State(saved, current.coerceAtLeast(0))
        val task: () -> Unit = {
            if (generation == saveGeneration.get()) {
                try {
                    if (!restoreEnabled()) {
                        target.clear()
                    } else {
                        target.save(state)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Could not keep the sessions: ${e.message}")
                }
            }
        }
        pendingSave.set(task)
        schedulePendingSave()
    }

    private fun schedulePendingSave() {
        if (!saveRunning.compareAndSet(false, true)) return
        try {
            saveExecutor.execute {
                while (true) {
                    pendingSave.getAndSet(null)?.invoke()
                    if (pendingSave.get() == null) {
                        saveRunning.set(false)
                        if (pendingSave.get() != null && saveRunning.compareAndSet(false, true)) continue
                        break
                    }
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            saveRunning.set(false)
            Log.w(TAG, "Session save was rejected: ${e.message}")
        }
    }

    private fun cancelPendingSave() {
        saveGeneration.incrementAndGet()
        pendingSave.set(null)
    }

    fun restore(rows: Int, cols: Int, widthPx: Int, heightPx: Int): Boolean {
        val target = store ?: return false
        if (!restoreEnabled()) return false
        val state = target.load() ?: return false
        val started = ArrayList<Pair<Int, TerminalSession>>()
        restoring = true
        try {
            state.sessions.take(MAX_SESSIONS).forEachIndexed { index, saved ->
                val session = newSession(
                    rows, cols, widthPx, heightPx,
                    startDirectory = saved.directory,
                    restoredOutput = saved.output,
                    sessionName = saved.name
                )
                started += index to session
            }
        } finally {
            restoring = false
        }
        if (started.isEmpty()) return false
        val current = started.indexOfFirst { it.first == state.current }.takeIf { it >= 0 } ?: 0
        val sessionToNotify = synchronized(sessions) {
            currentSessionIndex = current
            currentSession
        }
        notifySessionChanged(sessionToNotify)
        return true
    }

    val currentSession: TerminalSession?
        get() = synchronized(sessions) {
            if (currentSessionIndex in 0 until sessions.size) {
                sessions[currentSessionIndex]
            } else {
                null
            }
        }

    fun snapshot(): List<TerminalSession> = synchronized(sessions) { ArrayList(sessions) }

    fun sessionCount(): Int = synchronized(sessions) { sessions.size }

    fun canCreateSession(): Boolean = synchronized(sessions) { sessions.size < MAX_SESSIONS }

    fun sessionAt(index: Int): TerminalSession? = synchronized(sessions) { sessions.getOrNull(index) }

    fun addListener(listener: SessionListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: SessionListener) {
        listeners.remove(listener)
    }

    private fun notifySessionChanged(session: TerminalSession?) {
        mainHandler.post {
            onSessionChanged?.invoke(session)
            for (listener in listeners) {
                listener.onSessionChanged(session)
            }
        }
    }

    fun newSession(
        rows: Int = 24,
        cols: Int = 80,
        widthPx: Int = 0,
        heightPx: Int = 0,
        onRedraw: (() -> Unit)? = null,
        startDirectory: String? = null,
        restoredOutput: String? = null,
        failsafeMode: Boolean = false,
        accountName: String? = null,
        sessionName: String? = null
    ): TerminalSession {
        val session = TerminalSession(context.applicationContext, rows, cols, widthPx, heightPx, onRedraw, failsafeMode, accountName, sessionName)
        session.startDirectory = startDirectory
        session.restoredOutput = restoredOutput
        session.numberProvider = { synchronized(sessions) { sessions.indexOf(session) + 1 }.coerceAtLeast(1) }
        session.onWorkingDirectoryChanged = { notifySessionChanged(session) }
        session.stopOtherSessionsBeforeRepair = {
            snapshot().filter { it !== session }.forEach { other ->
                removeSession(other)
                other.awaitProcessExit(3_000)
            }
        }
        val startTime = System.currentTimeMillis()
        session.onSessionFinished = { exitCode ->
            val duration = System.currentTimeMillis() - startTime
            salu.Kandoraq.miauterm.runtime.DebianRuntime.recordRuntimeEvent(
                context,
                "Session finished with exit code $exitCode after ${duration}ms"
            )
            if (exitCode == 0 && duration > SESSION_START_GRACE_MS) {
                removeSession(session)
            }
        }
        session.onCloseRequested = {
            removeSession(session)
        }
        synchronized(sessions) {
            check(sessions.size < MAX_SESSIONS) { "Miauterm supports up to $MAX_SESSIONS sessions." }
            sessions.add(session)
            currentSessionIndex = sessions.size - 1
        }
        try {
            startExecutor.execute { session.start() }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            Log.w(TAG, "Session start was rejected: ${e.message}")
            threadStartFallback(session)
        }
        notifySessionChanged(session)
        saveState()
        return session
    }

    private fun threadStartFallback(session: TerminalSession) {
        Thread({ session.start() }, "Miauterm-SessionStart").apply { isDaemon = true }.start()
    }

    fun switchTo(index: Int) {
        val sessionToNotify: TerminalSession?
        synchronized(sessions) {
            if (index in 0 until sessions.size && index != currentSessionIndex) {
                currentSessionIndex = index
                sessionToNotify = currentSession
            } else {
                return
            }
        }
        notifySessionChanged(sessionToNotify)
        saveState()
    }

    fun discardDeadSessions() {
        val dead: List<TerminalSession>
        synchronized(sessions) {
            dead = sessions.filter { !it.isRunning && !it.isStarting }
            if (dead.isEmpty()) return
            sessions.removeAll(dead.toSet())
            currentSessionIndex = if (sessions.isEmpty()) -1 else 0
        }
        dead.forEach { runCatching { it.destroy() } }
        notifySessionChanged(if (sessions.isEmpty()) null else currentSession)
        saveState()
    }

    fun removeSession(session: TerminalSession) {
        val sessionToNotify: TerminalSession?
        val toDestroy = synchronized(sessions) {
            val idx = sessions.indexOf(session)
            if (idx < 0) return
            sessions.removeAt(idx)
                if (sessions.isEmpty()) {
                    currentSessionIndex = -1
                    sessionToNotify = null
                } else {
                    currentSessionIndex = currentSessionIndex.coerceIn(0, sessions.size - 1)
                    sessionToNotify = currentSession
                }
            session
        }
        toDestroy.destroy()
        notifySessionChanged(sessionToNotify)
        saveState()
    }

    fun destroyAll(
        forget: Boolean = true,
        waitForProcesses: Boolean = false,
        notify: Boolean = true
    ) {
        val sessionsToDestroy: List<TerminalSession>
        synchronized(sessions) {
            sessionsToDestroy = ArrayList(sessions)
            sessions.clear()
            currentSessionIndex = -1
        }
        for (s in sessionsToDestroy) {
            s.destroy()
        }
        if (waitForProcesses) {
            sessionsToDestroy.forEach { it.awaitProcessExit(3_000) }
        }
        if (forget) {
            cancelPendingSave()
            val target = store
            if (waitForProcesses) {
                try {
                    saveExecutor.submit { target?.clear() }.get(5, java.util.concurrent.TimeUnit.SECONDS)
                } catch (e: Exception) {
                    Log.w(TAG, "Could not clear saved sessions before replacing Debian", e)
                }
            } else {
                try {
                    saveExecutor.execute { target?.clear() }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                }
            }
        }
        if (notify) notifySessionChanged(null)
    }

    companion object {
        private const val TAG = "SessionManager"
        const val MAX_SESSIONS = 8
        const val PREF_RESTORE_SESSIONS = "restore_sessions"
        const val SESSION_START_GRACE_MS = 1500L
    }
}
