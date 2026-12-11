package salu.Kandoraq.miauterm

import salu.Kandoraq.Miauterm.R
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.Toast
import java.lang.ref.WeakReference
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import salu.Kandoraq.Miauterm.databinding.ActivityMainBinding
import salu.Kandoraq.miauterm.runtime.DebianRuntime
import salu.Kandoraq.miauterm.runtime.Environment
import salu.Kandoraq.miauterm.runtime.MiautermCommandInstaller
import salu.Kandoraq.miauterm.runtime.RootfsAccess
import salu.Kandoraq.miauterm.service.MiautermService
import salu.Kandoraq.miauterm.session.SessionAdapter
import salu.Kandoraq.miauterm.session.SessionManager
import salu.Kandoraq.miauterm.session.TerminalSession
import salu.Kandoraq.miauterm.view.Chrome
import salu.Kandoraq.miauterm.view.ChromeDialog
import salu.Kandoraq.miauterm.view.ExtraKeysConfig
import salu.Kandoraq.miauterm.view.ExtraKeysLayout
import salu.Kandoraq.miauterm.view.ExtraKeysView
import salu.Kandoraq.miauterm.view.SessionTabsView
import salu.Kandoraq.miauterm.view.TerminalView
import salu.Kandoraq.miauterm.view.showInChrome

class MainActivity : AppCompatActivity() {

    companion object {
        @Volatile
        var instance: WeakReference<MainActivity>? = null
            private set

        @Volatile
        var pendingSessionCommand: String? = null
        @Volatile
        var pendingFailsafeSession = false
        @Volatile
        private var bootstrapJustCompleted = false

        private val bootstrapLock = Any()
        private var bootstrapInProgress = false
        private const val EXTRA_SHORTCUT_ACTION = "salu.Kandoraq.Miauterm.extra.SHORTCUT_ACTION"
        private const val SHORTCUT_NEW_SESSION = "new_session"
        private const val SHORTCUT_FAILSAFE = "failsafe"
        private const val SHORTCUT_SETTINGS = "settings"
        private const val PREF_NOTIFICATION_PERMISSION_ASKED = "notification_permission_asked"

        private fun runBootstrapOnce(
            app: android.content.Context,
            onProgress: ((Int) -> Unit)? = null,
            isCancelled: () -> Boolean
        ): Boolean {
            val owner = synchronized(bootstrapLock) {
                if (bootstrapInProgress) false else {
                    bootstrapInProgress = true
                    true
                }
            }
            if (!owner) {
                while (synchronized(bootstrapLock) { bootstrapInProgress }) {
                    if (isCancelled()) return false
                    Thread.sleep(250)
                }
                return !isCancelled() && DebianRuntime.isInstalled(app)
            }
            return try {
                DebianRuntime.install(app, onProgress, isCancelled = isCancelled)
            } finally {
                synchronized(bootstrapLock) { bootstrapInProgress = false }
            }
        }
    }

    private lateinit var binding: ActivityMainBinding

    private val drawerLayout: DrawerLayout get() = binding.drawerLayout
    private val terminalView: TerminalView get() = binding.terminalView
    private val extraKeysView: ExtraKeysView get() = binding.extraKeysView
    private val btnDrawerSettings: ImageView get() = binding.btnDrawerSettings
    private val btnDrawerFiles: ImageView get() = binding.btnDrawerFiles

    private val sessionRecyclerView: RecyclerView get() = binding.sessionRecyclerView
    private lateinit var sessionAdapter: SessionAdapter
    private val btnDrawerKeyboard: View get() = binding.btnDrawerKeyboard
    private val btnDrawerNewSession: View get() = binding.btnDrawerNewSession

    private lateinit var sessionManager: SessionManager
    private lateinit var extraKeysConfig: ExtraKeysConfig
    private val applyExtraKeysRunnable = Runnable { applyExtraKeys() }
    private val extraKeysExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Miauterm-ExtraKeys").apply { isDaemon = true }
    }
    private val extraKeysGeneration = java.util.concurrent.atomic.AtomicInteger()
    private var isBootstrapping = false
    private var runtimeInitializationStarted = false
    private var bootstrapDialog: BootstrapDialog? = null
    private val reinstallConfirmationHandler: () -> Boolean = { confirmRootfsReinstall() }
    @Volatile
    private var bootstrapCancelFlag: java.util.concurrent.atomic.AtomicBoolean? = null
    private var shortcutNewSession = false
    private var pendingShortcutAction: String? = null
    private var releaseCheckStarted = false

    private val notificationPermissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            android.widget.Toast.makeText(this, R.string.notification_permission_denied, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(getColor(R.color.miauterm_bar)),
            navigationBarStyle = SystemBarStyle.dark(getColor(R.color.miauterm_bar))
        )
        val preferences = PreferenceManager.getDefaultSharedPreferences(this)
        if (preferences.contains("app_language")) preferences.edit().remove("app_language").apply()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            AppCompatDelegate.getApplicationLocales().toLanguageTags() != "en"
        ) {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("en"))
        }
        pendingShortcutAction = parseShortcutAction(intent)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        val drawerPadding = (8 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.mainContent) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.navDrawer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top + drawerPadding, bars.right, bars.bottom + drawerPadding)
            insets
        }
        DebianRuntime.reinstallConfirmation = reinstallConfirmationHandler
        extraKeysConfig = ExtraKeysConfig(Environment.getHomeDir(this))

        setupBackPressedDispatcher()
        drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED)
        terminalView.onTerminalTouchWhenDrawerOpen = {
            if (drawerLayout.isDrawerOpen(GravityCompat.START)) {
                drawerLayout.closeDrawer(GravityCompat.START)
                true
            } else {
                false
            }
        }

        terminalView.onTextSizeChangedByPinch = { sp ->
            PreferenceManager.getDefaultSharedPreferences(this).edit()
                .putString("terminal_font_size", sp.toInt().toString())
                .apply()
        }

        extraKeysView.terminalView = terminalView
        terminalView.onSessionChanged = { extraKeysView.clearLatch() }
        extraKeysView.onMenuClick = {
            if (drawerLayout.isDrawerOpen(GravityCompat.START)) {
                drawerLayout.closeDrawer(GravityCompat.START)
            } else {
                drawerLayout.openDrawer(GravityCompat.START)
            }
        }

        terminalView.onUrlTapped = { url ->
            try {
                val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                if (clipboard != null) {
                    val clip = android.content.ClipData.newPlainText("URL", url)
                    clipboard.setPrimaryClip(clip)
                    Toast.makeText(this, getString(R.string.copied_url, url), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this, url, Toast.LENGTH_SHORT).show()
            }
        }

        btnDrawerFiles.setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, DebianFilesActivity::class.java))
        }

        btnDrawerSettings.setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        instance = WeakReference(this)
        initializeRuntime()
    }

    private fun initializeRuntime() {
        if (runtimeInitializationStarted || isFinishing || isDestroyed) return
        runtimeInitializationStarted = true

        sessionManager = MiautermService.getOrCreateSessionManager(this)
        try {
            MiautermService.start(this)
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "MiautermService.start failed", e)
        }

        sessionAdapter = SessionAdapter(
            sessionManager = sessionManager,
            onSelect = { index ->
                sessionManager.switchTo(index)
                drawerLayout.closeDrawer(GravityCompat.START)
            },
            onClose = { index -> closeSession(index) },
            onRename = { index -> showRenameSessionDialog(index) }
        )

        sessionRecyclerView.layoutManager = LinearLayoutManager(this)
        sessionRecyclerView.adapter = sessionAdapter

        binding.sessionTabs.onSelect = { index -> sessionManager.switchTo(index) }
        binding.sessionTabs.onClose = { index -> closeSession(index) }
        binding.sessionTabs.onNew = { createNewSession() }
        binding.sessionTabs.onRename = { index -> showRenameSessionDialog(index) }

        drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            private var shown = false
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
                if (slideOffset > 0f && !shown) {
                    shown = true
                    terminalView.hideKeyboard()
                    sessionAdapter.notifyDataSetChanged()
                    val active = sessionManager.currentSessionIndex
                    if (active in 0 until sessionAdapter.itemCount) {
                        sessionRecyclerView.post { sessionRecyclerView.scrollToPosition(active) }
                    }
                } else if (slideOffset == 0f) {
                    shown = false
                }
            }
        })

        sessionManager.onSessionChanged = { session ->
            runOnUiThread {
                if (isFinishing || isDestroyed || !runtimeInitializationStarted) return@runOnUiThread
                if (session == null) {
                    if (!isBootstrapping && !pendingFailsafeSession) {
                        MiautermService.stop(this)
                        finish()
                    }
                } else {
                    MiautermService.updateNotification(this)
                    terminalView.session = session
                    sessionAdapter.notifyDataSetChanged()
                    refreshTabs()
                    terminalView.invalidate()
                }
            }
        }

        btnDrawerKeyboard.setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            terminalView.showKeyboard()
        }

        btnDrawerNewSession.setOnClickListener {
            createNewSession()
            drawerLayout.closeDrawer(GravityCompat.START)
        }
        btnDrawerNewSession.setOnLongClickListener {
            showNewSessionDialog()
            drawerLayout.closeDrawer(GravityCompat.START)
            true
        }

        applyPreferences()
        requestNotificationPermissionOnFirstLaunch()
        val shortcut = pendingShortcutAction
        pendingShortcutAction = null
        if (shortcut != null) {
            confirmShortcut(shortcut)
            return
        }
        startAfterPreferences()
    }

    private fun parseShortcutAction(intent: Intent?): String? {
        val shortcut = intent?.getStringExtra(EXTRA_SHORTCUT_ACTION) ?: return null
        val expectedAction = when (shortcut) {
            SHORTCUT_SETTINGS -> "salu.Kandoraq.Miauterm.shortcut.SETTINGS"
            SHORTCUT_NEW_SESSION -> "salu.Kandoraq.Miauterm.shortcut.NEW_SESSION"
            SHORTCUT_FAILSAFE -> "salu.Kandoraq.Miauterm.shortcut.FAILSAFE"
            else -> return null
        }
        return shortcut.takeIf { intent.action == expectedAction }
    }

    private fun confirmShortcut(action: String) {
        val message = when (action) {
            SHORTCUT_SETTINGS -> R.string.shortcut_settings_confirm
            SHORTCUT_NEW_SESSION -> R.string.shortcut_new_session_confirm
            else -> R.string.shortcut_failsafe_confirm
        }
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton(R.string.yes) { _, _ ->
                when (action) {
                    SHORTCUT_SETTINGS -> {
                        startActivity(Intent(this, SettingsActivity::class.java))
                        finish()
                    }
                    SHORTCUT_NEW_SESSION -> {
                        shortcutNewSession = true
                        startAfterPreferences()
                    }
                    else -> {
                        pendingFailsafeSession = true
                        startAfterPreferences()
                    }
                }
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    private fun startAfterPreferences() {
        val systemReady = !pendingFailsafeSession && DebianRuntime.isInstalled(this)
        if (pendingFailsafeSession) {
            pendingFailsafeSession = false
            createNewSession(failsafeMode = true)
            terminalView.post { terminalView.showKeyboard() }
        } else if (!systemReady) {
            isBootstrapping = true
            val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
            bootstrapCancelFlag = cancelled
            val appContext = applicationContext
            val activityRef = java.lang.ref.WeakReference(this)
            val progress = BootstrapDialog(this)
            bootstrapDialog = progress
            progress.setOnCancel { cancelled.set(true) }
            try {
                progress.show()
            } catch (e: Exception) {
                android.util.Log.e("MainActivity", "Failed to show progress dialog", e)
            }
            val progressDone = java.util.concurrent.atomic.AtomicBoolean(false)
            kotlin.concurrent.thread(name = "Miauterm-Progress") {
                var tick = 12
                while (!progressDone.get() && !cancelled.get() && tick < 90) {
                    progress.postUpdate(tick)
                    tick += 2
                    try { Thread.sleep(400) } catch (_: InterruptedException) { break }
                }
            }
            kotlin.concurrent.thread(name = "Miauterm-Debian") {
                val success = try {
                    runBootstrapOnce(appContext, { percent ->
                        if (!cancelled.get()) {
                            progress.postUpdate(percent)
                        }
                    }, cancelled::get)
                } catch (t: Throwable) {
                    android.util.Log.e("MainActivity", "Bootstrap failed", t)
                    false
                }
                progressDone.set(true)
                if (success) bootstrapJustCompleted = true
                activityRef.get()?.runOnUiThread {
                    val activity = activityRef.get() ?: return@runOnUiThread
                    bootstrapJustCompleted = false
                    val finishBootstrap = Runnable {
                        try {
                            progress.takeIf { it.isShowing }?.dismiss()
                        } catch (_: Exception) {}
                        activity.bootstrapDialog = null
                        activity.bootstrapCancelFlag = null
                        activity.isBootstrapping = false
                        if (activity.isFinishing || activity.isDestroyed || cancelled.get()) return@Runnable
                        if (success) {
                            activity.startInitialSession()
                        } else {
                            val detail = DebianRuntime.lastInstallError
                            val message = if (detail.isNullOrBlank()) activity.getString(R.string.debian_install_failed)
                            else activity.getString(R.string.debian_install_failed_details, detail)
                            AlertDialog.Builder(activity)
                                .setTitle(R.string.debian_install_failed_title)
                                .setMessage(message)
                                .setPositiveButton(R.string.debian_install_retry) { _, _ ->
                                    activity.startAfterPreferences()
                                }
                                .setNegativeButton(android.R.string.cancel, null)
                                .showInChrome()
                        }
                    }
                    if (success) {
                        progress.complete()
                        activity.window?.decorView?.postDelayed(finishBootstrap, 500)
                    } else {
                        finishBootstrap.run()
                    }
                }
            }
        } else {
            if (shortcutNewSession) {
                shortcutNewSession = false
                createNewSession()
            } else if (sessionManager.sessionCount() == 0) {
                startInitialSession()
            } else {
                val current = sessionManager.currentSession ?: sessionManager.sessionAt(0)
                terminalView.session = current
                sessionAdapter.notifyDataSetChanged()
                refreshTabs()
                terminalView.invalidate()
            }
            terminalView.post {
                terminalView.showKeyboard()
            }
        }
    }

    private fun confirmExit() {
        AlertDialog.Builder(this)
            .setTitle(R.string.exit_confirm_title)
            .setMessage(R.string.exit_confirm_message)
            .setPositiveButton(R.string.yes) { _, _ ->
                MiautermService.instance?.exitAll() ?: run {
                    sessionManager.destroyAll()
                    finish()
                }
            }
            .setNegativeButton(R.string.no, null)
            .showInChrome()
    }

    private fun closeSession(index: Int) {
        val session = sessionManager.sessionAt(index) ?: return
        if (sessionManager.sessionCount() > 1) {
            sessionManager.removeSession(session)
            sessionAdapter.notifyDataSetChanged()
            refreshTabs()
            MiautermService.updateNotification(this)
        } else {
            confirmExit()
        }
    }

    private fun refreshTabs() {
        if (!::sessionManager.isInitialized) return
        val sessions = sessionManager.snapshot()
        val tabs = sessions.mapIndexed { index, session ->
            SessionTabsView.Tab(
                session.sessionName?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.session_label, index + 1)
            )
        }
        val active = sessionManager.currentSessionIndex
        binding.sessionTabs.update(tabs, active, canAdd = sessions.size < SessionManager.MAX_SESSIONS)
        updateNewSessionState(sessions.size < SessionManager.MAX_SESSIONS)
    }

    override fun onResume() {
        super.onResume()
        applyPreferences()

        applyExtraKeys(watch = true)
        if (!::sessionManager.isInitialized || !::sessionAdapter.isInitialized) return
        if (bootstrapJustCompleted && !isBootstrapping && DebianRuntime.isInstalled(this)) {
            bootstrapJustCompleted = false
            startInitialSession()
            return
        }
        var current = sessionManager.currentSession
        if (current != null && (current.isRunning || current.isStarting)) {
            terminalView.session = current
        } else if (!isBootstrapping && DebianRuntime.isInstalled(this) && !pendingFailsafeSession) {
            if (current != null) sessionManager.discardDeadSessions()
            restoreOrCreateSession()
        }
        if (!isBootstrapping && pendingFailsafeSession) {
            pendingFailsafeSession = false
            createNewSession(failsafeMode = true)
        }
        current = sessionManager.currentSession
        if (!isBootstrapping && DebianRuntime.isInstalled(this)) {
            pendingSessionCommand?.let { command ->
                val target = current ?: createNewSession()
                if (target.isRunning) {
                    pendingSessionCommand = null
                    target.write("$command\r")
                }
            }
        }
        terminalView.requestLayout()
        terminalView.postInvalidate()
        refreshTabs()
        checkForReleaseNotification()
    }

    private fun checkForReleaseNotification() {
        if (releaseCheckStarted) return
        if (!androidx.core.app.NotificationManagerCompat.from(this).areNotificationsEnabled()) return
        releaseCheckStarted = true
        val preferences = PreferenceManager.getDefaultSharedPreferences(this)
        val now = System.currentTimeMillis()
        val lastCheck = preferences.getLong("last_github_release_check", 0L)
        if (now - lastCheck < 24L * 60L * 60L * 1000L) return
        preferences.edit().putLong("last_github_release_check", now).apply()
        Thread({
            when (val result = GitHubUpdateChecker.check()) {
                is GitHubUpdateChecker.Result.Available -> GitHubUpdateChecker.postNotification(applicationContext, result.release)
                GitHubUpdateChecker.Result.Current, is GitHubUpdateChecker.Result.Failed -> Unit
            }
        }, "Miauterm-ReleaseCheck").apply { isDaemon = true }.start()
    }

    override fun onStop() {
        super.onStop()

        if (::sessionManager.isInitialized) sessionManager.saveState()
    }

    override fun onPause() {
        super.onPause()
        terminalView.clearSelection()
        if (::extraKeysConfig.isInitialized) {
            runCatching { extraKeysExecutor.execute { extraKeysConfig.stopWatching() } }
        }
        terminalView.removeCallbacks(applyExtraKeysRunnable)
    }

    internal fun reloadExtraKeys() {
        if (::extraKeysConfig.isInitialized) applyExtraKeys(force = true)
    }

    private fun applyExtraKeys(force: Boolean = false, watch: Boolean = false) {
        if (!::extraKeysConfig.isInitialized || isDestroyed) return
        val generation = extraKeysGeneration.incrementAndGet()
        val home = Environment.getHomeDir(applicationContext)
        val app = applicationContext
        val activityRef = java.lang.ref.WeakReference(this)
        try {
            extraKeysExecutor.execute {
                val result = runCatching {
                    extraKeysConfig.setHome(home)
                    if (DebianRuntime.isInstalled(app) && RootfsAccess.acquireShared(30_000)) {
                        try {
                            runCatching { MiautermCommandInstaller.install(app, Environment.getMiautermRoot(app)) }
                                .onFailure { android.util.Log.e("MainActivity", "Could not update miauterm-cmd in Debian", it) }
                            runCatching { extraKeysConfig.ensureConfigFile() }
                                .onFailure { android.util.Log.e("MainActivity", "Could not create the default extra-keys file", it) }
                        } finally {
                            RootfsAccess.releaseShared()
                        }
                    }
                    if (watch) {
                        extraKeysConfig.watch {
                            activityRef.get()?.runOnUiThread {
                                activityRef.get()?.let { activity ->
                                    activity.terminalView.removeCallbacks(activity.applyExtraKeysRunnable)
                                    activity.terminalView.postDelayed(activity.applyExtraKeysRunnable, 150)
                                }
                            }
                        }
                    }
                    if (force) extraKeysConfig.reload() else extraKeysConfig.loadIfChanged()
                }.onFailure { android.util.Log.e("MainActivity", "Could not apply extra-key configuration", it) }.getOrNull()
                    ?: return@execute
                val rows = result.rows
                    .filter { it.isNotEmpty() }
                    .ifEmpty { ExtraKeysLayout.DEFAULT_ROWS }
                activityRef.get()?.runOnUiThread {
                    val activity = activityRef.get() ?: return@runOnUiThread
                    if (activity.isFinishing || activity.isDestroyed || generation != activity.extraKeysGeneration.get()) return@runOnUiThread
                    activity.extraKeysView.setKeys(rows)
                    val bar = activity.binding.bottomBarContainer
                    val height = (ExtraKeysView.barHeightDp(rows.size) * activity.resources.displayMetrics.density).toInt()
                    if (bar.layoutParams.height != height) {
                        bar.layoutParams = bar.layoutParams.apply { this.height = height }
                    }
                    activity.extraKeysView.scrollLastRowToEnd()
                    result.error?.let { error ->
                        Toast.makeText(activity, activity.getString(R.string.extra_keys_error, error), Toast.LENGTH_LONG).show()
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            Unit
        }
    }

    internal fun reloadTerminalFont(): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val fontKey = prefs.getString("terminal_font", "jetbrains_mono") ?: "jetbrains_mono"
        return terminalView.setTerminalFont(fontKey, forceReload = true)
    }

    private var appliedPreferencesKey: String? = null

    private fun applyPreferences() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val signature = listOf(
            prefs.getString("terminal_font_size", "11"),
            prefs.getString("terminal_font", "jetbrains_mono"),
            prefs.getBoolean("show_session_tabs", true),
            prefs.getBoolean("keep_screen_on", false),
            prefs.getBoolean("secure_screen", false),
            salu.Kandoraq.miauterm.emulator.TerminalColor.currentThemeId
        ).joinToString("|")
        if (signature == appliedPreferencesKey) return
        appliedPreferencesKey = signature
        val fontSizeStr = prefs.getString("terminal_font_size", "11") ?: "11"
        val fontSize = fontSizeStr.toFloatOrNull() ?: 11f
        terminalView.setTerminalTextSize(fontSize)

        if (prefs.contains("terminal_theme")) prefs.edit().remove("terminal_theme").apply()
        salu.Kandoraq.miauterm.emulator.TerminalColor.applyTheme("miauterm")

        salu.Kandoraq.miauterm.emulator.TerminalColor.takeRemap()?.let { remap ->
            if (::sessionManager.isInitialized) {
                sessionManager.snapshot().forEach { it.emulator.remapColors(remap) }
            }
        }
        Chrome.apply()
        terminalView.applyTheme()
        applyChrome()

        val showTabs = prefs.getBoolean("show_session_tabs", true)
        binding.sessionTabs.visibility = if (showTabs) View.VISIBLE else View.GONE

        val fontKey = prefs.getString("terminal_font", "jetbrains_mono") ?: "jetbrains_mono"
        terminalView.setTerminalFont(fontKey)

        val keepScreenOn = prefs.getBoolean("keep_screen_on", false)
        if (keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        val secureScreen = prefs.getBoolean("secure_screen", false)
        if (secureScreen) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun applyChrome() {
        val p = Chrome.palette

        window.setBackgroundDrawable(ColorDrawable(p.bg))
        drawerLayout.setBackgroundColor(p.bg)
        drawerLayout.setScrimColor(Chrome.withAlpha(Chrome.BLACK, 220))
        binding.sessionTabs.applyPalette()
        binding.bottomBarContainer.setBackgroundColor(p.bar)
        extraKeysView.applyPalette()

        binding.navDrawer.setBackgroundColor(p.bar)
        binding.drawerTitle.setTextColor(p.text)
        binding.drawerSessionsLabel.setTextColor(p.textFaint)
        val iconTint = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
            intArrayOf(p.accent, p.textDim)
        )
        btnDrawerSettings.background = Chrome.flatPressable(p.bar, p.raisedHigh)
        btnDrawerFiles.background = Chrome.flatPressable(p.bar, p.raisedHigh)
        btnDrawerSettings.stateListAnimator = null
        btnDrawerFiles.stateListAnimator = null
        btnDrawerSettings.imageTintList = iconTint
        btnDrawerFiles.imageTintList = iconTint
        binding.drawerKeyboardIcon.imageTintList = ColorStateList.valueOf(p.textDim)
        binding.drawerKeyboardLabel.setTextColor(p.textDim)
        btnDrawerKeyboard.background = Chrome.flatPressable(p.bar, p.raisedHigh)
        btnDrawerKeyboard.elevation = 0f
        updateNewSessionState(btnDrawerNewSession.isEnabled)
        btnDrawerNewSession.elevation = 0f
        if (::sessionAdapter.isInitialized) sessionAdapter.notifyDataSetChanged()

        binding.mainContent.setBackgroundColor(p.bar)
        val barStyle = if (p.dark) SystemBarStyle.dark(p.bar) else SystemBarStyle.light(p.bar, p.bar)
        enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
    }

    private fun updateNewSessionState(enabled: Boolean) {
        val p = Chrome.palette
        btnDrawerNewSession.isEnabled = enabled
        binding.drawerNewSessionLabel.isEnabled = enabled
        binding.drawerNewSessionIcon.isEnabled = enabled
        btnDrawerNewSession.background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), ColorDrawable(p.raised))
            addState(intArrayOf(android.R.attr.state_focused), ColorDrawable(p.raisedHigh))
            addState(
                intArrayOf(android.R.attr.state_pressed),
                ColorDrawable(Chrome.mix(p.accentStrong, p.fg, 0.18f))
            )
            addState(intArrayOf(), ColorDrawable(p.accentStrong))
        }
        val contentTint = ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(p.textFaint, p.onAccent)
        )
        binding.drawerNewSessionLabel.setTextColor(contentTint)
        binding.drawerNewSessionIcon.imageTintList = contentTint
    }

    private fun confirmRootfsReinstall(): Boolean {
        if (isFinishing || isDestroyed) return false
        val confirmed = java.util.concurrent.atomic.AtomicBoolean(false)
        val latch = java.util.concurrent.CountDownLatch(1)
        val dialogRef = java.util.concurrent.atomic.AtomicReference<AlertDialog?>(null)
        runOnUiThread {
            if (isFinishing || isDestroyed) {
                latch.countDown()
                return@runOnUiThread
            }
            try {
                val dialog = AlertDialog.Builder(this)
                    .setTitle(R.string.debian_reinstall_confirm_title)
                    .setMessage(R.string.debian_reinstall_confirm_message)
                    .setNegativeButton(android.R.string.cancel) { _, _ -> latch.countDown() }
                    .setPositiveButton(R.string.pref_reset_debian_title) { _, _ ->
                        confirmed.set(true)
                        latch.countDown()
                    }
                    .setOnCancelListener { latch.countDown() }
                    .setOnDismissListener { latch.countDown() }
                    .create()
                ChromeDialog.style(dialog)
                dialogRef.set(dialog)
                dialog.show()
            } catch (e: Exception) {
                android.util.Log.w("MainActivity", "Could not show rootfs confirmation", e)
                latch.countDown()
            }
        }
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(120)
        while (true) {
            if (latch.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)) return confirmed.get()
            if (bootstrapCancelFlag?.get() == true || System.nanoTime() >= deadline) {
                runOnUiThread { dialogRef.getAndSet(null)?.dismiss() }
                return false
            }
        }
    }

    private fun restoreOrCreateSession() {
        if (!DebianRuntime.isInstalled(this) && !pendingFailsafeSession) return
        if (sessionManager.restore(terminalView.rows, terminalView.cols, terminalView.width, terminalView.height)) {
            terminalView.session = sessionManager.currentSession
            sessionAdapter.notifyDataSetChanged()
            refreshTabs()
            MiautermService.updateNotification(this)
        } else {
            createNewSession()
        }
    }

    private fun showNewSessionDialog() {
        if (!sessionManager.canCreateSession()) {
            Toast.makeText(this, R.string.max_sessions_reached, Toast.LENGTH_SHORT).show()
            return
        }
        val p = Chrome.palette
        val density = resources.displayMetrics.density
        val nameInput = android.widget.EditText(this).apply {
            hint = getString(R.string.new_session_name_hint)
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(p.text)
            setHintTextColor(p.textFaint)
            setPadding((12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt())
            background = Chrome.flatPressable(p.raised, p.raisedHigh)
        }
        val failsafe = android.widget.CheckBox(this).apply {
            text = getString(R.string.new_session_failsafe)
            setTextColor(p.text)
            buttonTintList = ColorStateList.valueOf(p.accent)
        }
        val content = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((24 * density).toInt(), (8 * density).toInt(), (24 * density).toInt(), 0)
            addView(nameInput, android.widget.LinearLayout.LayoutParams(-1, -2))
            addView(failsafe, android.widget.LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = (8 * density).toInt()
            })
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.drawer_new_session)
            .setView(content)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.create) { _, _ ->
                val name = nameInput.text?.toString()?.trim()?.take(48)?.ifBlank { null }
                val session = createNewSession(failsafeMode = failsafe.isChecked, sessionName = name)
                session.sessionName = name
                sessionAdapter.notifyDataSetChanged()
                refreshTabs()
                android.widget.Toast.makeText(
                    this,
                    getString(R.string.session_created, name ?: getString(R.string.drawer_new_session)),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            .create()
        dialog.show()
        ChromeDialog.style(dialog)
        nameInput.requestFocus()
    }

    private fun showRenameSessionDialog(index: Int) {
        val session = sessionManager.sessionAt(index) ?: return
        val p = Chrome.palette
        val density = resources.displayMetrics.density
        val input = android.widget.EditText(this).apply {
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(session.sessionName.orEmpty())
            hint = getString(R.string.new_session_name_hint)
            setTextColor(p.text)
            setHintTextColor(p.textFaint)
            setPadding((12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt())
            background = Chrome.flatPressable(p.raised, p.raisedHigh)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.session_rename_title)
            .setView(input)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = input.text?.toString()?.trim()?.take(48)?.ifBlank { null }
                session.sessionName = name
                sessionAdapter.notifyDataSetChanged()
                refreshTabs()
                MiautermService.updateNotification(this)
            }
            .create()
        ChromeDialog.style(dialog).show()
        input.requestFocus()
    }

    private fun createNewSession(failsafeMode: Boolean = false, sessionName: String? = null): TerminalSession {
        if (!sessionManager.canCreateSession()) {
            Toast.makeText(this, R.string.max_sessions_reached, Toast.LENGTH_SHORT).show()
            return sessionManager.currentSession
                ?: throw IllegalStateException("No current session is available at the session limit.")
        }
        val session = sessionManager.newSession(
            rows = terminalView.rows,
            cols = terminalView.cols,
            widthPx = terminalView.width,
            heightPx = terminalView.height,
            failsafeMode = failsafeMode,
            sessionName = sessionName
        )
        terminalView.session = session
        sessionAdapter.notifyDataSetChanged()
        refreshTabs()
        return session
    }

    private fun setupBackPressedDispatcher() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (drawerLayout.isDrawerOpen(GravityCompat.START)) {
                    drawerLayout.closeDrawer(GravityCompat.START)
                    return
                }
                if (!::sessionManager.isInitialized) {
                    finish()
                    return
                }

                if (sessionManager.sessionCount() > 1) {
                    val current = sessionManager.currentSession
                    if (current != null) {
                        sessionManager.removeSession(current)
                        sessionAdapter.notifyDataSetChanged()
                        refreshTabs()
                        return
                    }
                }

                confirmExit()
            }
        })
    }

    private fun startInitialSession() {
        applyExtraKeys()
        sessionManager.discardDeadSessions()
        if (shortcutNewSession) {
            shortcutNewSession = false
            createNewSession()
            terminalView.post { terminalView.showKeyboard() }
        } else {
            openInitialSession()
        }
    }

    private fun requestNotificationPermissionOnFirstLaunch() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return
        val preferences = PreferenceManager.getDefaultSharedPreferences(this)
        if (preferences.getBoolean(PREF_NOTIFICATION_PERMISSION_ASKED, false)) return
        preferences.edit().putBoolean(PREF_NOTIFICATION_PERMISSION_ASKED, true).apply()
        notificationPermissionRequest.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun openInitialSession() {
        restoreOrCreateSession()
        terminalView.post { terminalView.showKeyboard() }
    }

    override fun onDestroy() {
        if (DebianRuntime.reinstallConfirmation === reinstallConfirmationHandler) {
            DebianRuntime.reinstallConfirmation = null
        }
        if (::extraKeysConfig.isInitialized) extraKeysConfig.stopWatching()
        extraKeysExecutor.shutdownNow()
        try {
            if (bootstrapDialog?.isShowing == true) {
                bootstrapDialog?.dismiss()
            }
        } catch (e: Exception) {}
        bootstrapDialog = null
        if (::sessionManager.isInitialized) {
            sessionManager.onSessionChanged = null
        }
        terminalView.onUrlTapped = null
        terminalView.onTextSizeChangedByPinch = null
        terminalView.session = null
        if (instance?.get() == this) instance = null
        if (runtimeInitializationStarted && ::sessionManager.isInitialized && sessionManager.sessionCount() == 0) {
            MiautermService.stop(this)
        }
        super.onDestroy()
    }
}
