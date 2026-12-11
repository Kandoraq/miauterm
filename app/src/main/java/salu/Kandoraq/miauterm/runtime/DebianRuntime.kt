package salu.Kandoraq.miauterm.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Environment as AndroidEnvironment
import androidx.preference.PreferenceManager
import android.util.Log
import salu.Kandoraq.Miauterm.BuildConfig
import salu.Kandoraq.miauterm.api.ApiServer
import salu.Kandoraq.miauterm.pty.PtyNative
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

object DebianRuntime {
    private const val TAG = "DebianRuntime"
    private const val RESOLV_CONF_HEADER = "# Managed by Miauterm. Android DNS with public fallback.\n"
    private const val CUSTOM_RESOLV_CONF_HEADER = "# Managed by Miauterm. Custom DNS.\n"
    const val PREF_CUSTOM_DNS_SERVERS = "custom_dns_servers"
    const val PREF_CUSTOM_HOSTNAME = "custom_hostname"
    private const val HOSTS_START = "# BEGIN Miauterm Debian repository addresses"
    private const val HOSTS_END = "# END Miauterm Debian repository addresses"
    private val FALLBACK_DNS_SERVERS = listOf("1.1.1.1", "8.8.8.8")
    private val PSEUDO_FILESYSTEMS = listOf("/dev", "/proc", "/sys")
    private val DNS_OVER_HTTPS_ENDPOINTS = listOf(
        "https://1.1.1.1/dns-query",
        "https://8.8.8.8/resolve"
    )
    private val networkMaintenance = Executors.newSingleThreadExecutor { task ->
        Thread(task, "Miauterm-NetworkSetup").apply { isDaemon = true }
    }
    private val hostRefreshExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "Miauterm-HostRefresh").apply { isDaemon = true }
    }
    private val repositoryDnsExecutor = java.util.concurrent.ThreadPoolExecutor(
        2,
        2,
        0L,
        TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue(2),
        { task -> Thread(task, "Miauterm-RepositoryDns").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    private const val MAX_REPOSITORY_HOSTS = 64
    private const val MAX_SOURCE_FILES = 128
    private const val MAX_SOURCE_BYTES = 1024 * 1024
    private const val MAX_SOURCE_TOTAL_BYTES = 4 * 1024 * 1024
    private const val MAX_LEGACY_CONFIG_FILE_BYTES = 16 * 1024 * 1024
    private const val PROMPT_HOOK_START = "# >>> Miauterm working directory hook >>>"
    private const val PROMPT_HOOK_END = "# <<< Miauterm working directory hook <<<"
    private const val HOST_REFRESH_DEADLINE_MS = 60_000L
    private val pendingHostRefreshes = ConcurrentHashMap.newKeySet<String>()
    private const val VERSION = 19
    private const val PORT_REMAP_GUEST_PATH = "/usr/lib/miauterm/libportmap.so"
    private val essentialCommands = listOf(
        "usr/bin/passwd",
        "usr/sbin/useradd",
        "usr/sbin/groupadd",
        "usr/sbin/userdel",
        "usr/sbin/usermod",
        "usr/bin/chown",
        "usr/bin/dpkg",
        "usr/bin/apt",
        "usr/bin/apt-get"
    )
    const val PREF_PROOT_DIAGNOSTICS = "proot_diagnostics"
    @Volatile
    var lastInstallError: String? = null
        private set
    @Volatile
    var reinstallConfirmation: (() -> Boolean)? = null
    private const val LOG_LIMIT = 2 * 1024 * 1024L

    private fun expectedVersionMarker(): String = "$VERSION\n${BuildConfig.ROOTFS_SHA256}\n"

    private fun readVersionMarker(root: File): String? = runCatching {
        val marker = File(root, ".miauterm-version")
        if (!marker.isFile || ElfLinkerPatcher.isSymlink(marker) || marker.length() > 128) return@runCatching null
        marker.readText().trim()
    }.getOrNull()

    fun isInstalled(context: Context): Boolean {
        val root = Environment.getMiautermRoot(context)
        return runCatching {
            readVersionMarker(root) == expectedVersionMarker().trim() &&
                File(root, "root").isDirectory && systemName(root) != null && shellPathWithoutRepair(root) != null &&
                hasDebianUsrMergeLinks(root) &&
                invalidEssentialCommand(root) == null &&
                MiautermCommandInstaller.isInstalled(root) &&
                runtimeBinariesPresent(context)
        }.getOrDefault(false)
    }

    internal fun shouldReuseRootfs(force: Boolean, rootfsWorks: Boolean, versionMatches: Boolean): Boolean =
        !force && rootfsWorks && versionMatches

    fun resetBundledDebian(context: Context): Boolean {
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        val previousLinuxUser = preferences.getString(PREF_LINUX_USER, null)
        val previousHostname = preferences.getString(PREF_CUSTOM_HOSTNAME, null)
        if (!preferences.edit()
                .remove(PREF_LINUX_USER)
                .remove(PREF_CUSTOM_HOSTNAME)
                .commit()
        ) {
            lastInstallError = "Could not reset Debian user and hostname settings"
            return false
        }

        if (install(context, force = true)) return true

        val restored = preferences.edit().apply {
            if (previousLinuxUser == null) remove(PREF_LINUX_USER) else putString(PREF_LINUX_USER, previousLinuxUser)
            if (previousHostname == null) remove(PREF_CUSTOM_HOSTNAME) else putString(PREF_CUSTOM_HOSTNAME, previousHostname)
        }.commit()
        if (!restored) Log.e(TAG, "Could not restore Debian settings after reset failed")
        return false
    }

    @Synchronized
    fun install(
        context: Context,
        onProgress: ((Int) -> Unit)? = null,
        force: Boolean = false,
        isCancelled: (() -> Boolean)? = null
    ): Boolean {
        if (!RootfsAccess.acquireExclusive(600_000)) {
            lastInstallError = "Debian sessions are still running; close them and try again"
            Log.w(TAG, lastInstallError.orEmpty())
            return false
        }
        try {
            val installLock = FileLocks.tryLock(listOf(File(context.filesDir, ".debian-install.lock")))
            if (installLock == null) {
                lastInstallError = "Another Debian installation is already in progress"
                Log.w(TAG, lastInstallError.orEmpty())
                return false
            }
            return installLock.use { installRootfs(context, onProgress, force, isCancelled) }
        } finally {
            RootfsAccess.releaseExclusive()
        }
    }

    private fun checkNotCancelled(isCancelled: (() -> Boolean)?) {
        if (isCancelled?.invoke() == true) throw java.util.concurrent.CancellationException("Debian setup was cancelled")
    }

    private fun installRootfs(
        context: Context,
        onProgress: ((Int) -> Unit)?,
        force: Boolean,
        isCancelled: (() -> Boolean)?
    ): Boolean {
        val root = Environment.getMiautermRoot(context)
        val archive = File(context.cacheDir, GuestArch.current.rootfsAsset)
        val staging = File(context.filesDir, "debian-install-staging")
        val previous = File(context.filesDir, "debian-install-previous")
        val failed = File(context.filesDir, "debian-install-failed")
        val restorePrevious = File(context.filesDir, "debian-restore-previous")
        return try {
            checkNotCancelled(isCancelled)
            onProgress?.invoke(2)
            verifyRuntimeBinaries(context)
            if (!root.exists()) {
                listOf(restorePrevious, previous).firstOrNull { it.isDirectory }?.let { backup ->
                    if (!backup.renameTo(root)) {
                        Log.w(TAG, "Could not restore the previous Linux rootfs")
                    }
                }
            }
            if (!force && root.exists() && (restorePrevious.isDirectory || previous.isDirectory)) {
                val currentWorks = existingRootfsUsable(context, root)
                if (!currentWorks) {
                    val backup = listOf(restorePrevious, previous).firstOrNull { it.isDirectory }
                    SafeDelete.deleteRecursively(failed)
                    if (backup != null && root.renameTo(failed) && backup.renameTo(root)) {
                        Log.w(TAG, "Restored the previous rootfs after verification failed")
                    } else if (!root.exists() && failed.isDirectory) {
                        failed.renameTo(root)
                    }
                }
            }

            if (root.exists()) {
                val existingMarker = readVersionMarker(root)
                val existingRootWorks = existingRootfsUsable(context, root)
                if (shouldReuseRootfs(force, existingRootWorks, existingMarker == expectedVersionMarker().trim())) {
                    verifyRootfs(root)
                    prepareHome(root)
                    MiautermCommandInstaller.install(context, root)
                    verifyRuntimeBinaries(context)
                    verifyProotStartsBash(context, root)
                    onProgress?.invoke(92)
                    updateResolvConf(root, networkDnsServers(context), customDnsServers(context))
                    File(context.filesDir, "rootfs-original.tar.zst").delete()
                    File(context.filesDir, "rootfs-original.installing").delete()
                    SafeDelete.deleteRecursively(previous)
                    SafeDelete.deleteRecursively(failed)
                    SafeDelete.deleteRecursively(restorePrevious)
                    lastInstallError = null
                    onProgress?.invoke(100)
                    return true
                }
                if (!force && reinstallConfirmation?.invoke() != true) {
                    lastInstallError = if (existingRootWorks) {
                        "Debian rootfs is from an older bundled version; confirm the upgrade to replace it."
                    } else {
                        "Debian rootfs is damaged or missing essential files; confirm replacing it. Replacing removes packages and files inside Debian."
                    }
                    Log.w(TAG, lastInstallError.orEmpty())
                    return false
                }
            }

            if (!SafeDelete.deleteRecursively(staging)) {
                val detail = SafeDelete.lastFailure?.let { ": $it" }.orEmpty()
                throw IllegalStateException("Could not clear the rootfs staging directory$detail")
            }
            staging.mkdirs()
            context.assets.open(GuestArch.current.rootfsAsset).use { input ->
                archive.outputStream().buffered().use { output -> input.copyTo(output) }
            }
            onProgress?.invoke(12)
            val result = PtyNative.extractTar(archive.absolutePath, staging.absolutePath) { percent ->
                onProgress?.invoke(percent)
            }
            if (result != 0) throw IllegalStateException("Rootfs archive extraction failed ($result)")
            checkNotCancelled(isCancelled)
            onProgress?.invoke(92)
            verifyRootfs(staging)
            ElfLinkerPatcher.patchAllDynamicLinkers(staging)
            ElfLinkerPatcher.ensureDynamicLinkerSymlinks(staging)
            ElfLinkerPatcher.fixAbsoluteSymlinks(staging)
            prepareHome(staging)
            MiautermCommandInstaller.install(context, staging)
            updateResolvConf(staging, networkDnsServers(context), customDnsServers(context))
            verifyProotStartsBash(context, staging)
            checkNotCancelled(isCancelled)
            FileInstaller.install(File(staging, ".miauterm-version"), expectedVersionMarker(), 420)

            if (!SafeDelete.deleteRecursively(previous)) {
                throw IllegalStateException("Could not clear the previous rootfs backup")
            }
            if (root.exists() && !root.renameTo(previous)) {
                throw IllegalStateException("Could not move the current Linux rootfs")
            }
            if (!staging.renameTo(root)) {
                if (!previous.renameTo(root)) {
                    Log.e(TAG, "Old rootfs remains at ${previous.absolutePath}")
                }
                throw IllegalStateException("Could not install the verified rootfs")
            }
            verifyRootfs(root)
            verifyProotStartsBash(context, root)
            if (!SafeDelete.deleteRecursively(previous)) {
                Log.w(TAG, "Could not remove the previous rootfs backup")
            }
            SafeDelete.deleteRecursively(failed)
            SafeDelete.deleteRecursively(restorePrevious)
            File(context.filesDir, "rootfs-original.tar.zst").delete()
            lastInstallError = null
            onProgress?.invoke(100)
            true
        } catch (e: Exception) {
            lastInstallError = e.message ?: e.javaClass.simpleName
            Log.e(TAG, "Could not install the Linux rootfs", e)
            false
        } finally {
            archive.delete()
            SafeDelete.deleteRecursively(staging)
        }
    }

    internal fun prepareHome(root: File) {
        val rootHome = File(root, "root")
        ElfLinkerPatcher.requireContained(root, rootHome)
        check(!ElfLinkerPatcher.isSymlink(rootHome)) {
            "Debian /root must not be a symbolic link"
        }
        val legacyConfig = File(rootHome, ".cortex")
        if (legacyConfig.isDirectory && !ElfLinkerPatcher.isSymlink(legacyConfig)) {
            ElfLinkerPatcher.requireContained(root, legacyConfig)
            val configDir = File(rootHome, ".config/miauterm")
            ElfLinkerPatcher.requireContained(root, configDir)
            check(!ElfLinkerPatcher.isSymlink(configDir)) { "Debian Miauterm configuration must not be a symlink" }
            migrateLegacyConfigFiles(root, legacyConfig, configDir)
            SafeDelete.deleteRecursively(legacyConfig)
        }
        removeUnusedAndroidPlaceholders(rootHome)
        migrateManagedReadme(root, rootHome)

        val devDirectory = File(root, "dev")
        check(!ElfLinkerPatcher.isSymlink(devDirectory) && (devDirectory.isDirectory || devDirectory.mkdirs())) {
            "Could not create /dev in Debian"
        }
        val devPts = File(devDirectory, "pts")
        check(!ElfLinkerPatcher.isSymlink(devPts) && (devPts.isDirectory || devPts.mkdirs())) {
            "Could not create /dev/pts in Debian"
        }
        val ptmx = File(root, "dev/ptmx")
        if (!ptmx.exists()) check(ElfLinkerPatcher.createSymlink("pts/ptmx", ptmx)) {
            "Could not link /dev/ptmx to /dev/pts/ptmx"
        }

        val profileDirectory = File(root, "etc/profile.d")
        ElfLinkerPatcher.requireContained(root, profileDirectory)
        check(!ElfLinkerPatcher.isSymlink(profileDirectory)) { "Debian /etc/profile.d must not be a symlink" }
        check(profileDirectory.isDirectory || profileDirectory.mkdirs()) {
            "Could not create the Linux login profile directory"
        }
        val aptConfigDirectory = File(root, "etc/apt/apt.conf.d")
        ElfLinkerPatcher.requireContained(root, aptConfigDirectory)
        check(!ElfLinkerPatcher.isSymlink(aptConfigDirectory) &&
            (aptConfigDirectory.isDirectory || aptConfigDirectory.mkdirs())
        ) {
            "Could not create the Debian apt configuration directory"
        }
        val aptTerminalConfig = File(aptConfigDirectory, "99miauterm-no-pty")
        check(!ElfLinkerPatcher.isSymlink(aptTerminalConfig)) {
            "Debian apt terminal configuration must not be a symlink"
        }
        ElfLinkerPatcher.requireContained(root, aptTerminalConfig)
        FileInstaller.install(
            aptTerminalConfig,
            "Dpkg::Use-Pty \"0\";\nDpkg::Progress-Fancy \"0\";\n",
            420
        )
        val loginDefs = File(root, "etc/login.defs")
        check(!ElfLinkerPatcher.isSymlink(loginDefs)) { "Debian /etc/login.defs must not be a symlink" }
        val loginDefsText = if (loginDefs.isFile) loginDefs.readText() else ""
        val createHome = Regex("(?m)^[ \\t]*CREATE_HOME[ \\t]+[^\\r\\n]*")
        val updatedLoginDefs = if (createHome.containsMatchIn(loginDefsText)) {
            createHome.replace(loginDefsText, "CREATE_HOME yes")
        } else {
            "${loginDefsText.trimEnd()}${if (loginDefsText.isBlank()) "" else "\n"}CREATE_HOME yes\n"
        }
        if (updatedLoginDefs != loginDefsText) {
            ElfLinkerPatcher.requireContained(root, loginDefs)
            FileInstaller.install(loginDefs, updatedLoginDefs, 420)
        }
        val motd = File(root, "etc/motd")
        ElfLinkerPatcher.requireContained(root, motd)
        if (!ElfLinkerPatcher.isSymlink(motd)) {
            if (!motd.exists() || (motd.isFile && motd.length() == 0L)) {
                motd.writeText("Welcome to Debian in Miauterm.\n\n")
            }
        }
        val motdProfile = File(profileDirectory, "99-miauterm-motd.sh")
        ElfLinkerPatcher.requireContained(root, motdProfile)
        FileInstaller.install(
            motdProfile,
            "case \$- in\n" +
                "  *i*)\n" +
                "    if [ -z \"\${MIAUTERM_MOTD_SHOWN:-}\" ]; then\n" +
                "      export MIAUTERM_MOTD_SHOWN=1\n" +
                "      [ ! -r /etc/motd ] || cat /etc/motd\n" +
                "    fi\n" +
                "    ;;\n" +
                "esac\n",
            420
        )
        val promptProfile = File(profileDirectory, "99-miauterm-prompt.sh")
        ElfLinkerPatcher.requireContained(root, promptProfile)
        FileInstaller.install(
            promptProfile,
            "# Managed by Miauterm.\n" +
                "[ -n \"\${BASH_VERSION:-}\" ] || return\n" +
                "case \$- in *i*) ;; *) return ;; esac\n" +
                "PS1=\"\\[\\e[1;32m\\]\\u@\${MIAUTERM_HOSTNAME:-localhost}\\[\\e[0m\\] \\[\\e[34m\\]\\w\\[\\e[0m\\]\\$ \"\n" +
                "__miauterm_report_cwd() { local p=\${PWD//%/%25}; p=\${p// /%20}; p=\${p//+/%2B}; p=\${p//#/%23}; p=\${p//\$'\\a'/%07}; p=\${p//\$'\\e'/%1B}; p=\${p//\$'\\r'/%0D}; p=\${p//\$'\\n'/%0A}; printf '\\033]7;file://%s\\007' \"\$p\"; }\n" +
                "if [[ \"\$(declare -p PROMPT_COMMAND 2>/dev/null)\" == 'declare -a'* ]]; then\n" +
                "  case \" \${PROMPT_COMMAND[*]} \" in *\" __miauterm_report_cwd \"*) ;; *) PROMPT_COMMAND+=('__miauterm_report_cwd') ;; esac\n" +
                "else\n" +
                "  case \";\${PROMPT_COMMAND:-};\" in *\";__miauterm_report_cwd;\"*) ;; *) PROMPT_COMMAND=\"\${PROMPT_COMMAND:+\${PROMPT_COMMAND};}__miauterm_report_cwd\" ;; esac\n" +
                "fi\n",

            420
        )
        val colorsProfile = File(profileDirectory, "99-miauterm-colors.sh")
        ElfLinkerPatcher.requireContained(root, colorsProfile)
        FileInstaller.install(
            colorsProfile,
            "case \$- in *i*) ;; *) return ;; esac\n" +
                "if command -v dircolors >/dev/null 2>&1; then\n" +
                "  eval \"\$(dircolors -b)\"\n" +
                "  alias ls='ls --color=auto'\n" +
                "fi\n",
            420
        )
    }

    internal fun ensurePromptHookAfterUserRc(root: File, accountHome: File): Boolean = runCatching {
        ElfLinkerPatcher.requireContained(root, accountHome)
        check(accountHome.isDirectory && !ElfLinkerPatcher.isSymlink(accountHome)) {
            "Debian account home is not a safe directory"
        }
        val bashrc = File(accountHome, ".bashrc")
        ElfLinkerPatcher.requireContained(root, bashrc)
        if (ElfLinkerPatcher.isSymlink(bashrc)) return false
        val current = if (bashrc.isFile) String(readRegularFileNoFollow(bashrc), Charsets.UTF_8) else ""
        val withoutManagedBlocks = removePromptHookBlocks(current) ?: return false
        val block = "$PROMPT_HOOK_START\n" +
            "[ -r /etc/profile.d/99-miauterm-prompt.sh ] && . /etc/profile.d/99-miauterm-prompt.sh\n" +
            "$PROMPT_HOOK_END\n"
        val updated = withoutManagedBlocks.trimEnd().let { existing ->
            if (existing.isEmpty()) block else "$existing\n\n$block"
        }
        if (updated == current) return false
        val mode = if (bashrc.isFile) {
            runCatching { android.system.Os.stat(bashrc.absolutePath).st_mode and 0x1ff }.getOrDefault(420)
        } else 420
        FileInstaller.install(bashrc, updated, mode)
    }.onFailure { error ->
        Log.w(TAG, "Could not install the Bash working-directory hook", error)
    }.getOrDefault(false)

    private fun removePromptHookBlocks(contents: String): String? {
        var remaining = contents
        while (true) {
            val start = remaining.indexOf(PROMPT_HOOK_START)
            if (start < 0) return remaining
            val end = remaining.indexOf(PROMPT_HOOK_END, start + PROMPT_HOOK_START.length)
            if (end < 0) return null
            var blockEnd = end + PROMPT_HOOK_END.length
            if (blockEnd < remaining.length && remaining[blockEnd] == '\n') blockEnd++
            remaining = remaining.removeRange(start, blockEnd)
        }
    }

    private fun removeUnusedAndroidPlaceholders(rootHome: File) {
        val androidDirectory = File(rootHome, "android")
        if (ElfLinkerPatcher.isSymlink(androidDirectory)) {
            if (!ElfLinkerPatcher.deleteIfExists(androidDirectory)) {
                Log.w(TAG, "Could not remove the unused Android storage link at ${androidDirectory.path}")
            }
            return
        }
        if (!androidDirectory.isDirectory) return
        val children = androidDirectory.listFiles() ?: return
        val placeholders = children.filter { child ->
            child.name in setOf("Download", "Documents") &&
                child.isDirectory &&
                !ElfLinkerPatcher.isSymlink(child) &&
                child.list()?.isEmpty() == true
        }
        val removed = placeholders.count { it.delete() }
        if (removed == placeholders.size && placeholders.size == children.size && placeholders.isNotEmpty()) {
            if (!androidDirectory.delete()) {
                Log.w(TAG, "Could not remove the unused Android storage directory at ${androidDirectory.path}")
            }
        }
    }

    internal fun migrateLegacyConfigFiles(root: File, legacyConfig: File, configDir: File) {
        if (!legacyConfig.isDirectory || ElfLinkerPatcher.isSymlink(legacyConfig)) return
        ElfLinkerPatcher.requireContained(root, legacyConfig)
        ElfLinkerPatcher.requireContained(root, configDir)
        check(!ElfLinkerPatcher.isSymlink(configDir)) { "Debian Miauterm configuration must not be a symlink" }
        check(configDir.isDirectory || configDir.mkdirs()) { "Could not create Debian Miauterm configuration" }
        legacyConfig.listFiles().orEmpty()
            .filter { it.name in setOf("keys", "keys.example", "font.ttf") }
            .forEach { source ->
                val target = File(configDir, source.name)
                if (ElfLinkerPatcher.isSymlink(source) || target.exists() || ElfLinkerPatcher.isSymlink(target)) return@forEach
                val contents = runCatching { readRegularFileNoFollow(source) }
                    .onFailure { Log.w(TAG, "Skipping unsafe legacy configuration file ${source.name}", it) }
                    .getOrNull() ?: return@forEach
                ElfLinkerPatcher.requireContained(root, source)
                ElfLinkerPatcher.requireContained(root, target)
                FileInstaller.install(target, contents, 384)
            }
    }

    private fun readRegularFileNoFollow(file: File): ByteArray {
        val options = arrayOf<java.nio.file.OpenOption>(
            java.nio.file.StandardOpenOption.READ,
            java.nio.file.LinkOption.NOFOLLOW_LINKS
        )
        return java.nio.channels.FileChannel.open(file.toPath(), *options).use { channel ->
            check(channel.size() in 0..MAX_LEGACY_CONFIG_FILE_BYTES.toLong()) { "Legacy configuration is too large" }
            val output = java.io.ByteArrayOutputStream(channel.size().toInt())
            val buffer = java.nio.ByteBuffer.allocate(8192)
            while (channel.read(buffer) > 0) {
                buffer.flip()
                check(output.size() + buffer.remaining() <= MAX_LEGACY_CONFIG_FILE_BYTES) {
                    "Legacy configuration is too large"
                }
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                output.write(bytes)
                buffer.clear()
            }
            output.toByteArray()
        }
    }

    private fun migrateManagedReadme(root: File, rootHome: File) {
        check(!ElfLinkerPatcher.isSymlink(rootHome)) { "Debian account home must not be a symlink" }
        ElfLinkerPatcher.requireContained(root, rootHome)
        val previous = File(root, "README.md")
        ElfLinkerPatcher.requireContained(root, previous)
        val homeReadme = File(rootHome, "README.md")
        var destination = when {
            !homeReadme.exists() || isManagedReadme(homeReadme) -> homeReadme
            else -> File(rootHome, "Miauterm-README.md")
        }
        ElfLinkerPatcher.requireContained(root, destination)
        var suffix = 2
        while (destination.exists() && !isManagedReadme(destination)) {
            destination = File(rootHome, "Miauterm-README-$suffix.md")
            ElfLinkerPatcher.requireContained(root, destination)
            suffix++
        }
        runCatching {
            FileInstaller.install(destination, managedReadmeContents(), 420)
            if (isManagedReadme(previous) && !ElfLinkerPatcher.deleteIfExists(previous)) {
                Log.w(TAG, "Could not remove the old Miauterm README at ${previous.path}")
            }
        }.onFailure { Log.w(TAG, "Could not update the Miauterm README", it) }
    }

    private fun isManagedReadme(file: File): Boolean = runCatching {
        if (!file.isFile || ElfLinkerPatcher.isSymlink(file)) return@runCatching false
        file.inputStream().use { input ->
            val header = ByteArray(64)
            val count = input.read(header)
            count > 0 && String(header, 0, count, Charsets.UTF_8).startsWith("# Miauterm Linux system")
        }
    }.getOrDefault(false)

    internal fun managedReadmeContents(): String =
        "# Miauterm Linux system\n\n" +
            "This Debian system is launched by Miauterm through PRoot. No separate terminal app is required.\n\n" +
            "## Shared folders\n\n" +
            "`~/android` is created only after Download and Documents access is enabled and permission is granted in Miauterm Settings. New Linux sessions bind only those two shared folders when enabled. PRoot also exposes Android `/dev`, `/proc`, and `/sys` pseudo-filesystems for terminal devices, process data, and hardware reporting. Debian's other directories remain in the app-private root filesystem; Android `/system`, `/data`, and general shared storage are not bound. Changing shared-folder access does not alter running sessions.\n\n" +
            "## Terminal startup\n\n" +
            "The MOTD is shown when an interactive shell starts. The prompt shows the current directory in blue, using `~` at home and paths such as `~/projects` as you move into folders. The account and configured Debian hostname appear in bold green.\n\n" +
            "## Extra keys\n\n" +
            "Customize keys in `~/.config/miauterm/keys` using nested arrays:\n\n" +
            "```text\n[\n  [\"ESC\", \"/\", \"-\", \"HOME\", \"UP\", \"END\", \"PGUP\"],\n  [\"TAB\", \"CTRL\", \"ALT\", \"LEFT\", \"DOWN\", \"RIGHT\", \"PGDN\"]\n]\n```\n\n" +
            "Select extra-key buttons in Miauterm Settings. Edit the Termux-style nested-array layout from Debian at `~/.config/miauterm/keys` with a text editor, then run `miauterm-cmd run keysreload`.\n\n" +
            "Use Debian's `su` command to switch accounts inside the current shell. It is provided by Debian's `util-linux` package and follows Debian's normal account and password rules. The `root` identity remains simulated by PRoot and does not grant Android root access.\n\n" +
            "Miauterm checks Debian usr-merge links before startup: `/bin -> usr/bin`, `/sbin -> usr/sbin`, and `/lib -> usr/lib`. Matching files are merged; conflicting files stop repair without being overwritten. The bundled and validated rootfs is Debian ${GuestArch.current.rootfsName}. Other distributions are not supported by Debian startup checks.\n\n" +
            "Use Miauterm Settings to view or clear PRoot diagnostics, open a failsafe session, read the rootfs and symlink guide, back up or restore files, or reset the bundled Debian system. Reset replaces the complete Debian root filesystem and restores the Debian user and hostname settings to defaults. Custom DNS and other Miauterm settings stay unchanged. Export a backup first if you need to keep files or packages.\n\n" +
            "## Network settings\n\n" +
            "Set custom DNS servers and a Debian hostname from Miauterm Settings > Network. DNS accepts up to three IPv4 or IPv6 addresses separated by commas. Leave it blank to use Android-provided DNS with public fallbacks. The hostname sets the shell prompt, `\$HOSTNAME`, `\$MIAUTERM_HOSTNAME`, `/etc/hostname`, and the guest results of `gethostname()` and `uname()` used by Fastfetch. Android's kernel hostname is unchanged. Debian process and hardware reporting use the bound `/proc` and `/sys` views.\n\n" +
            "Miauterm maps guest server binds from port 80 to 2080 and 443 to 2443. Loopback clients use the same mapping; connections to remote hosts keep their original ports. Guest services listen on the mapped high ports, which are also shown in local server notifications. For outgoing SSH, install Debian's `openssh-client` with `apt install openssh-client`, then connect with `ssh user@host`. Miauterm does not install SSH packages automatically or start an SSH server.\n\n" +
            "Miauterm checks GitHub Releases once a day while the app is in use when notifications are enabled, or when you tap Settings > Updates & Support > Check for updates. If a newer release exists, Android shows a notification that opens the release page in your browser; APK download and installation remain manual.\n\n" +
            "This Miauterm build is version ${BuildConfig.VERSION_NAME}.\n\n" +
            "The `root` shell identity is simulated by PRoot; it is not Android root. Linux account names do not create separate Android security identities. Miauterm does not start a privileged chroot session.\n"

    internal fun prepareRestoredRootfs(context: Context, root: File) {
        verifyRootfs(root)
        prepareHome(root)
        MiautermCommandInstaller.install(context, root)
        verifyRuntimeBinaries(context)
        verifyProotStartsBash(context, root)
        FileInstaller.install(File(root, ".miauterm-version"), expectedVersionMarker(), 420)
    }

    private fun verifyProotStartsBash(context: Context, root: File) {
        val proot = prootBinary(context).absolutePath
        val shell = shellPathWithoutRepair(root)
            ?: throw IllegalStateException(
                "Cannot verify PRoot startup: no executable shell found in ${root.absolutePath}"
            )
        val args = arrayOf(
            "--link2symlink", "--kill-on-exit", "--rootfs=${root.absolutePath}",
            "--root-id", "--pwd=/root",
            "/" + shell.relativeTo(root).invariantSeparatorsPath,
            "-c",
            "/usr/sbin/useradd --help >/dev/null && " +
                "/usr/sbin/groupadd --help >/dev/null && " +
                "/usr/bin/passwd --help >/dev/null && " +
                "/usr/bin/chown --version >/dev/null && " +
                "/usr/bin/dpkg --version >/dev/null && " +
                "/usr/bin/apt --version >/dev/null && " +
                "/usr/bin/apt-get --version >/dev/null"
        )
        val process = ProcessBuilder(listOf(proot) + args.toList())
            .directory(File(root, "root"))
            .redirectErrorStream(true)
            .apply {
                this.environment().apply {
                    clear()
                    DebianRuntime.environment(context, failsafe = true, rootfs = root).forEach { entry ->
                        val separator = entry.indexOf("=")
                        if (separator > 0) put(entry.substring(0, separator), entry.substring(separator + 1))
                    }
                }
            }
            .start()
        val (output, exitCode) = runProcess(process, 120_000)
        check(exitCode == 0) {
            output.ifEmpty {
                "PRoot could not start ${shellPath(root)} from ${root.absolutePath} (exit $exitCode)"
            }
        }
    }

    private fun runProcess(process: Process, timeoutMs: Long): Pair<String, Int> {
        val output = StringBuilder()
        val readerThread = Thread({
            try {
                process.inputStream.bufferedReader().use { reader ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        synchronized(output) {
                            output.append(buffer, 0, count)
                            if (output.length > 4096) output.delete(0, output.length - 2048)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }, "Miauterm-ProotProbe").apply { isDaemon = true }
        readerThread.start()
        val rootPid = runCatching {
            (process.javaClass.getDeclaredField("pid").apply { isAccessible = true }.get(process) as Number).toInt()
        }.getOrDefault(-1)
        val tracking = java.util.concurrent.atomic.AtomicBoolean(rootPid > 0)
        val descendants = ConcurrentHashMap<Int, String>()
        val descendantTracker = if (rootPid > 0) Thread({
            while (tracking.get() && process.isAlive) {
                processDescendants(rootPid).forEach { (pid, startTime) -> descendants[pid] = startTime }
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }, "Miauterm-ProbeChildren").apply { isDaemon = true; start() } else null
        val finished = process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        tracking.set(false)
        descendantTracker?.join(500)
        if (!finished) {
            if (rootPid > 0) killProcessTree(rootPid)
            ignoreFailure { process.destroyForcibly() }
            ignoreFailure { process.inputStream.close() }
            readerThread.join(2_000)
            throw IllegalStateException("Linux command timed out after ${timeoutMs / 1000} seconds")
        }
        killTrackedDescendants(descendants)
        readerThread.join(2_000)
        if (readerThread.isAlive) {
            ignoreFailure { process.inputStream.close() }
            readerThread.join(1_000)
        }
        val text = synchronized(output) { output.toString().trim() }
        return text to process.exitValue()
    }


    internal fun parseProcStat(stat: String): Pair<Int, String>? {
        val closeParen = stat.lastIndexOf(')')
        if (closeParen < 0) return null
        val fields = stat.substring(closeParen + 1).trim().split(Regex("\\s+"))
        val parentPid = fields.getOrNull(1)?.toIntOrNull() ?: return null
        val startTime = fields.getOrNull(19) ?: return null
        return parentPid to startTime
    }

    private fun processStartTime(pid: Int): String? = runCatching {
        parseProcStat(File("/proc/$pid/stat").readText())?.second
    }.getOrNull()

    private fun processDescendants(rootPid: Int): Map<Int, String> {
        val parentByPid = HashMap<Int, Int>()
        val startTimeByPid = HashMap<Int, String>()
        File("/proc").listFiles()?.forEach { entry ->
            val pid = entry.name.toIntOrNull() ?: return@forEach
            val parsed = runCatching { parseProcStat(File(entry, "stat").readText()) }.getOrNull() ?: return@forEach
            parentByPid[pid] = parsed.first
            startTimeByPid[pid] = parsed.second
        }
        val descendants = LinkedHashMap<Int, String>()
        val pending = ArrayDeque<Int>()
        pending.add(rootPid)
        while (pending.isNotEmpty()) {
            val parent = pending.removeFirst()
            parentByPid.forEach { (pid, ppid) ->
                if (ppid == parent && pid != rootPid && pid !in descendants) {
                    startTimeByPid[pid]?.let { descendants[pid] = it }
                    pending.add(pid)
                }
            }
        }
        return descendants
    }

    private fun killTrackedDescendants(descendants: Map<Int, String>) {
        val live = descendants.keys.filter { pid ->
            processStartTime(pid) == descendants[pid]
        }
        live.forEach { pid -> ignoreFailure { android.system.Os.kill(pid, android.system.OsConstants.SIGTERM) } }
        if (live.isNotEmpty()) {
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        live.forEach { pid ->
            if (processStartTime(pid) == descendants[pid]) {
                ignoreFailure { android.system.Os.kill(pid, android.system.OsConstants.SIGKILL) }
            }
        }
    }

    private fun killProcessTree(rootPid: Int) {
        try {
            val childrenByParent = HashMap<Int, MutableList<Int>>()
            File("/proc").listFiles()?.forEach { entry ->
                val pid = entry.name.toIntOrNull() ?: return@forEach
                val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: return@forEach
                val closeParen = stat.lastIndexOf(')')
                if (closeParen < 0) return@forEach
                val fields = stat.substring(closeParen + 1).trim().split(Regex("\\s+"))
                val ppid = fields.getOrNull(1)?.toIntOrNull() ?: return@forEach
                childrenByParent.getOrPut(ppid) { ArrayList() }.add(pid)
            }
            val descendants = ArrayList<Int>()
            val queue = ArrayDeque<Int>()
            queue.add(rootPid)
            while (queue.isNotEmpty()) {
                val parent = queue.removeFirst()
                childrenByParent[parent]?.forEach { child ->
                    descendants.add(child)
                    queue.add(child)
                }
            }
            descendants.asReversed().forEach { pid ->
                ignoreFailure { android.system.Os.kill(pid, android.system.OsConstants.SIGKILL) }
            }
        } catch (_: Exception) {
        }
    }

    private fun nativeLibraryFile(context: Context, name: String): File {
        val directory = context.applicationInfo.nativeLibraryDir
        check(!directory.isNullOrBlank()) {
            "Android did not extract the native runtime for ${GuestArch.current.displayName}"
        }
        return File(directory, name)
    }

    private fun prootBinary(context: Context): File = nativeLibraryFile(context, "libproot.so")

    private fun prootLoader(context: Context): File = nativeLibraryFile(context, "libprootloader.so")

    private fun verifyRuntimeBinaries(context: Context) {
        for (file in listOf(prootBinary(context), prootLoader(context))) {
            check(file.isFile && file.length() > 0L && file.canExecute()) {
                "PRoot runtime is missing or not executable: ${file.absolutePath}. Reinstall the APK."
            }
        }
    }

    private fun runtimeBinariesPresent(context: Context): Boolean = runCatching {
        verifyRuntimeBinaries(context)
    }.isSuccess

    internal fun existingRootfsStructureUsable(root: File): Boolean = runCatching {
        validateDebianRootfsIdentity(root)
        check(File(root, "root").isDirectory) { "Debian /root is missing" }
        check(shellPathWithoutRepair(root) != null) { "Debian has no executable shell" }
        check(invalidEssentialCommand(root) == null) { "Debian commands are incomplete" }
    }.isSuccess

    internal fun existingRootfsUsable(context: Context, root: File): Boolean =
        existingRootfsStructureUsable(root) && runCatching {
            verifyRuntimeBinaries(context)
            verifyProotStartsBash(context, root)
        }.isSuccess

    private fun shellPathWithoutRepair(root: File): File? =
        listOf("usr/bin/bash", "bin/bash", "usr/bin/sh", "bin/sh")
            .asSequence()
            .map { File(root, it) }
            .firstOrNull { it.isFile && it.canExecute() && isGuestElf(it) }

    internal fun verifyRootfs(root: File) {
        validateDebianRootfsIdentity(root)
        repairDebianUsrMergeLinks(root)
        val shell = shellPath(root)
            ?: throw IllegalStateException(
                "Debian has no valid ${GuestArch.current.displayName} bash or sh at /usr/bin/bash, /bin/bash, /usr/bin/sh, or /bin/sh."
            )
        check(isGuestElf(shell)) {
            "The Debian shell is not a little-endian ${GuestArch.current.displayName} executable"
        }
        val invalidCommand = invalidEssentialCommand(root)
        check(invalidCommand == null) {
            "Debian command /$invalidCommand is missing, truncated, or not an executable ${GuestArch.current.displayName} binary."
        }
        check(File(root, "root").isDirectory || File(root, "root").mkdirs()) {
            "Could not prepare /root in Debian"
        }
    }

    private fun validateDebianRootfsIdentity(root: File) {
        val osRelease = File(root, "etc/os-release")
        if (!osRelease.isFile || osRelease.readLines().none { it.trim() == "ID=debian" } ||
            !File(root, "etc/debian_version").isFile
        ) {
            throw IllegalStateException("The root filesystem is not a supported Debian installation.")
        }
    }

    private fun invalidCommand(root: File, paths: List<String>): String? =
        paths.firstOrNull { path ->
            val command = File(root, path)
            !command.isFile || command.length() < 4096L ||
                !command.canExecute() || !isGuestElf(command)
        }

    private fun invalidEssentialCommand(root: File): String? = invalidCommand(root, essentialCommands)

    private fun repairDebianUsrMergeLinks(root: File) {
        for ((name, target) in listOf("bin" to "usr/bin", "sbin" to "usr/sbin", "lib" to "usr/lib")) {
            val link = File(root, name)
            val targetDir = File(root, target)
            ElfLinkerPatcher.requireContained(root, targetDir)
            if (!targetDir.exists() && !ElfLinkerPatcher.isSymlink(targetDir)) {
                check(targetDir.mkdirs()) { "Could not create Debian /$target directory" }
            }
            check(targetDir.isDirectory && !ElfLinkerPatcher.isSymlink(targetDir)) {
                "Debian /$target directory is missing or invalid"
            }
            if (ElfLinkerPatcher.readSymlink(link) == target) continue
            if (ElfLinkerPatcher.isSymlink(link)) {
                check(ElfLinkerPatcher.deleteIfExists(link)) { "Could not remove invalid Debian /$name symlink" }
            } else if (link.exists()) {
                check(link.isDirectory) { "Debian /$name is not a directory or symlink" }
                mergeUsrMergeDirectory(link, targetDir)
                check(link.delete()) { "Could not remove Debian /$name directory after migration" }
            }
            check(ElfLinkerPatcher.createSymlink(target, link)) { "Could not create Debian /$name -> $target symlink" }
            check(isUsrMergeLink(root, name, target)) {
                "Could not restore Debian /$name -> $target symlink"
            }
        }
    }

    private fun hasDebianUsrMergeLinks(root: File): Boolean =
        listOf("bin" to "usr/bin", "sbin" to "usr/sbin", "lib" to "usr/lib").all { (name, target) ->
            isUsrMergeLink(root, name, target)
        }

    private fun isUsrMergeLink(root: File, name: String, target: String): Boolean {
        val link = File(root, name)
        val targetDir = File(root, target)
        return ElfLinkerPatcher.isSymlink(link) && targetDir.isDirectory &&
            runCatching { link.canonicalFile == targetDir.canonicalFile }.getOrDefault(false)
    }

    private fun mergeUsrMergeDirectory(source: File, destination: File) {
        val children = source.listFiles()
            ?: throw IllegalStateException("Could not read ${source.absolutePath}")
        for (child in children) {
            val target = File(destination, child.name)
            if (!target.exists() && !ElfLinkerPatcher.isSymlink(target)) {
                check(child.renameTo(target)) { "Could not migrate ${child.absolutePath} into ${target.absolutePath}" }
                continue
            }
            if (!ElfLinkerPatcher.isSymlink(child) && child.isDirectory &&
                !ElfLinkerPatcher.isSymlink(target) && target.isDirectory
            ) {
                mergeUsrMergeDirectory(child, target)
                check(child.delete()) { "Could not remove merged directory ${child.absolutePath}" }
                continue
            }
            val duplicate = when {
                ElfLinkerPatcher.isSymlink(child) && ElfLinkerPatcher.isSymlink(target) ->
                    ElfLinkerPatcher.readSymlink(child) == ElfLinkerPatcher.readSymlink(target)
                !ElfLinkerPatcher.isSymlink(child) && !ElfLinkerPatcher.isSymlink(target) &&
                    child.isFile && target.isFile -> filesMatch(child, target)
                else -> false
            }
            check(duplicate) { "Conflicting Debian files at ${child.absolutePath} and ${target.absolutePath}" }
            check(ElfLinkerPatcher.deleteIfExists(child)) { "Could not remove duplicate ${child.absolutePath}" }
        }
    }

    private fun filesMatch(first: File, second: File): Boolean {
        if (first.length() != second.length()) return false
        first.inputStream().buffered().use { left ->
            second.inputStream().buffered().use { right ->
                val leftBuffer = ByteArray(8192)
                val rightBuffer = ByteArray(8192)
                while (true) {
                    val leftCount = left.read(leftBuffer)
                    val rightCount = right.read(rightBuffer)
                    if (leftCount != rightCount) return false
                    if (leftCount < 0) return true
                    for (index in 0 until leftCount) {
                        if (leftBuffer[index] != rightBuffer[index]) return false
                    }
                }
            }
        }
    }

    internal fun shellPathForSession(root: File): File? = shellPathWithoutRepair(root)

    internal fun shellProbeSummary(root: File): String =
        listOf("usr/bin/bash", "bin/bash", "usr/bin/sh", "bin/sh").joinToString("; ") { path ->
            val candidate = File(root, path)
            val symlink = ElfLinkerPatcher.readSymlink(candidate)
            "$path(exists=${candidate.exists()},file=${candidate.isFile},read=${candidate.canRead()}," +
                "exec=${candidate.canExecute()},arch=${isGuestElf(candidate)}," +
                "link=${symlink ?: "none"})"
        }

    private fun shellPath(root: File): File? {
        val candidates = listOf("usr/bin/bash", "bin/bash", "usr/bin/sh", "bin/sh")
            .map { File(root, it) }
        candidates.firstOrNull { it.isFile && it.canExecute() }?.let { return it }

        val repairable = candidates.firstOrNull { it.isFile && isGuestElf(it) } ?: return null
        if (repairable.setExecutable(true, true) || repairable.canExecute()) {
            Log.w(TAG, "Restored execute permission on Linux shell ${repairable.absolutePath}")
            return repairable
        }
        Log.e(TAG, "Linux shell exists but cannot be made executable: ${repairable.absolutePath}")
        return null
    }

    private fun isGuestElf(file: File): Boolean = runCatching {
        val header = ByteArray(20)
        file.inputStream().use { input ->
            var read = 0
            while (read < header.size) {
                val count = input.read(header, read, header.size - read)
                if (count < 0) break
                read += count
            }
            read == header.size && GuestArch.current.matchesElfHeader(header)
        }
    }.getOrDefault(false)

    fun systemName(context: Context): String? = systemName(Environment.getMiautermRoot(context))

    private fun systemName(root: File): String? {
        val release = File(root, "etc/os-release").takeIf { it.isFile }?.readLines().orEmpty()
        val pretty = release.firstOrNull { it.startsWith("PRETTY_NAME=") }
            ?.substringAfter('=')?.trim()?.trim('\"', '\'')
        if (!pretty.isNullOrBlank()) return pretty
        return release.firstOrNull { it.startsWith("ID=") }?.substringAfter('=')?.trim()?.trim('\"', '\'')
            ?.takeIf { it.isNotBlank() }
    }

    data class LaunchCommand(val command: String, val arguments: Array<String>)

    fun launchCommand(context: Context, prootArguments: Array<String>): LaunchCommand {
        verifyRuntimeBinaries(context)
        val proot = prootBinary(context)
        if (!diagnosticsEnabled(context)) {
            return LaunchCommand(proot.absolutePath, prootArguments)
        }
        val log = prootLog(context)
        log.parentFile?.mkdirs()
        val cache = File(context.cacheDir, "proot-tmp").apply { mkdirs() }
        val loader = prootLoader(context)
        val script =
            "LOG_FILE='${shellQuote(log.absolutePath)}'\n" +
                "if [ -f \"\$LOG_FILE\" ] && [ \"$(/system/bin/wc -c < \"\$LOG_FILE\")\" -gt $LOG_LIMIT ]; then : > \"\$LOG_FILE\"; fi\n" +
                "export PROOT_LOADER='${shellQuote(loader.absolutePath)}'\n" +
                "export PROOT_TMP_DIR='${shellQuote(cache.absolutePath)}'\n" +
                "if [ \"\$MIAUTERM_PROOT_DIAGNOSTICS\" = 1 ]; then\n" +
                "  FIFO=\"\$PROOT_TMP_DIR/proot-log-\$\$\"\n" +
                "  if /system/bin/mkfifo \"\$FIFO\" 2>/dev/null; then\n" +
                "    /system/bin/tee -a \"\$LOG_FILE\" < \"\$FIFO\" >&2 & LOGGER=$!\n" +
                "    '${shellQuote(proot.absolutePath)}' -v 2 \"\$@\" 2>\"\$FIFO\"; STATUS=$?\n" +
                "    wait \$LOGGER; /system/bin/rm -f \"\$FIFO\"; exit \$STATUS\n" +
                "  fi\n" +
                "  exec '${shellQuote(proot.absolutePath)}' -v 2 \"\$@\"\n" +
                "fi\n" +
                "exec '${shellQuote(proot.absolutePath)}' \"\$@\"\n"
        return LaunchCommand("/system/bin/sh", arrayOf("-c", script, "miauterm") + prootArguments)
    }

    private fun shellQuote(value: String): String = value.replace("'", "'\\''")

    fun prootLog(context: Context): File = File(context.filesDir, "proot/proot.log")

    fun recordRuntimeEvent(context: Context, message: String) {
        if (!diagnosticsEnabled(context)) return
        runCatching {
            val log = prootLog(context)
            log.parentFile?.mkdirs()
            synchronized(DebianRuntime::class.java) {
                if (log.length() > LOG_LIMIT) log.writeText("")
                val timestamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date())
                log.appendText("[$timestamp] $message\n")
            }
        }.onFailure { Log.w(TAG, "Could not write startup diagnostic", it) }
    }

    fun diagnosticsEnabled(context: Context): Boolean = PreferenceManager
        .getDefaultSharedPreferences(context).getBoolean(PREF_PROOT_DIAGNOSTICS, false)

    fun clearProotLog(context: Context): Boolean {
        val log = prootLog(context)
        return !log.exists() || log.delete()
    }

    private val pendingResolverUpdates = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    private var lastResolverSummary: String? = null

    fun shellArguments(context: Context, guestDirectory: String?, failsafe: Boolean = false, accountOverride: LinuxAccount? = null): Array<String> {
        val rootfs = Environment.getMiautermRoot(context)
        migrateManagedReadme(rootfs, File(rootfs, "root"))
        updateHostnameFile(rootfs, configuredHostname(context))
        updateAndroidHostFile(rootfs)
        updateResolvConf(rootfs, networkDnsServers(context), customDnsServers(context))
        scheduleResolverUpdate(context, rootfs)
        lastResolverSummary?.let { recordRuntimeEvent(context, it) }
        val root = rootfs.absolutePath
        val account = accountOverride ?: selectedAccount(context, rootfs)
        if (account.shell.endsWith("/bash")) {
            ensurePromptHookAfterUserRc(rootfs, File(rootfs, account.home.removePrefix("/")))
        }
        val args = mutableListOf("--link2symlink", "--kill-on-exit", "--rootfs=$root")
        if (account.uid == 0) args += "--root-id" else args += "--change-id=${account.uid}:${account.gid}"
        args += "--pwd=${guestDirectory ?: account.home}"
        appendPseudoFilesystemBinds(args, rootfs)
        recordRuntimeEvent(context, "Mounted Android pseudo filesystems: ${PSEUDO_FILESYSTEMS.joinToString()}")
        if (ApiServer.connectionFile(context).isFile) {
            val connection = ApiServer.connectionDirectory(context)
            val target = File(rootfs, "run/miauterm-cmd")
            ElfLinkerPatcher.requireContained(rootfs, File(rootfs, "run"))
            ElfLinkerPatcher.requireContained(rootfs, target)
            check(!ElfLinkerPatcher.isSymlink(target)) {
                "Debian /run/miauterm-cmd must not be a symlink"
            }

            if (target.exists() && !target.isDirectory) {
                check(target.delete()) { "Could not replace Debian /run/miauterm-cmd" }
            }
            check(target.isDirectory || target.mkdirs()) {
                "Could not create Debian /run/miauterm-cmd"
            }
            args += "--bind=${connection.absolutePath}:/run/miauterm-cmd"
        }
        val accountHome = File(rootfs, account.home.removePrefix("/"))
        ElfLinkerPatcher.requireContained(rootfs, accountHome)
        val androidDirectory = File(accountHome, "android")
        ElfLinkerPatcher.requireContained(rootfs, androidDirectory)
        if (!failsafe && isSharedFolderAccessEnabled(context) &&
            !ElfLinkerPatcher.isSymlink(accountHome) &&
            !ElfLinkerPatcher.isSymlink(androidDirectory) &&
            (androidDirectory.isDirectory || androidDirectory.mkdirs())
        ) {
            publicDirectory(context, AndroidEnvironment.DIRECTORY_DOWNLOADS)?.let { host ->
                val guest = File(androidDirectory, "Download")
                ElfLinkerPatcher.requireContained(rootfs, guest)
                if (!ElfLinkerPatcher.isSymlink(guest) && (guest.isDirectory || guest.mkdirs())) {
                    args += "--bind=${host.absolutePath}:${account.home.trimEnd('/')}/android/Download"
                }
            }
            publicDirectory(context, "Documents")?.let { host ->
                val guest = File(androidDirectory, "Documents")
                ElfLinkerPatcher.requireContained(rootfs, guest)
                if (!ElfLinkerPatcher.isSymlink(guest) && (guest.isDirectory || guest.mkdirs())) {
                    args += "--bind=${host.absolutePath}:${account.home.trimEnd('/')}/android/Documents"
                }
            }
        }
        val shell = account.shell.takeIf { it.startsWith("/") && File(rootfs, it.removePrefix("/")).canExecute() }
            ?: shellPathWithoutRepair(rootfs)?.let { "/" + it.relativeTo(rootfs).invariantSeparatorsPath }
            ?: "/bin/sh"
        if (installPortRemapLibrary(context, rootfs)) {
            args += listOf(
                "/usr/bin/env",
                "LD_PRELOAD=$PORT_REMAP_GUEST_PATH",
                "MIAUTERM_PORT_REMAP=80:2080,443:2443",
                shell,
                "-l",
                "-i"
            )
        } else {
            args += listOf(shell, "-l", "-i")
        }
        return args.toTypedArray()
    }

    private fun installPortRemapLibrary(context: Context, root: File): Boolean = runCatching {
        val rootPath = root.canonicalFile
        val env = File(rootPath, "usr/bin/env")
        check(env.isFile && env.canExecute() && isGuestElf(env)) {
            "Debian /usr/bin/env is unavailable for ${GuestArch.current.displayName}; guest port mapping is disabled"
        }
        val library = File(rootPath, PORT_REMAP_GUEST_PATH.removePrefix("/"))
        var parent = library.parentFile ?: error("Invalid port map library path")
        while (parent != rootPath) {
            check(!ElfLinkerPatcher.isSymlink(parent)) { "Port map directory is a symlink: ${parent.path}" }
            check(parent.canonicalFile.path.startsWith(rootPath.path + File.separator)) {
                "Port map directory leaves the Debian root filesystem"
            }
            parent = parent.parentFile ?: error("Port map directory leaves the Debian root filesystem")
        }
        val bytes = context.assets.open(GuestArch.current.portRemapAsset).use { it.readBytes() }
        FileInstaller.install(library, bytes, 420)
        check(FileInstaller.holds(library, bytes)) { "Port map library verification failed" }
        recordRuntimeEvent(context, "Guest ports 80 and 443 are mapped to 2080 and 2443")
        true
    }.onFailure { error ->
        Log.w(TAG, "Guest port mapping is unavailable", error)
        recordRuntimeEvent(context, "Guest port mapping unavailable: ${error.message ?: error.javaClass.simpleName}")
    }.getOrDefault(false)


    private fun appendPseudoFilesystemBinds(args: MutableList<String>, rootfs: File) {
        PSEUDO_FILESYSTEMS.forEach { mountPath ->
            val host = File(mountPath)
            check(host.isDirectory) { "Android $mountPath is unavailable for the Linux session" }

            val guest = File(rootfs, mountPath.removePrefix("/"))
            check(!ElfLinkerPatcher.isSymlink(guest)) {
                "Debian $mountPath must be a directory, not a symlink"
            }
            check(guest.isDirectory || guest.mkdirs()) {
                "Could not prepare Debian $mountPath mount point"
            }
            Log.i(TAG, "Binding Android pseudo filesystem $mountPath")
            args += "--bind=${host.absolutePath}:$mountPath"
        }
    }

    private fun scheduleResolverUpdate(context: Context, root: File) {
        val key = root.absolutePath
        if (!pendingResolverUpdates.add(key)) return
        networkMaintenance.execute {
            try {
                if (!RootfsAccess.acquireShared(30_000)) {
                    throw IllegalStateException("Debian rootfs is busy")
                }
                val dnsServers: List<InetAddress>
                val customDns: List<String>
                try {
                    dnsServers = networkDnsServers(context)
                    customDns = customDnsServers(context)
                    updateResolvConf(root, dnsServers, customDns)
                } finally {
                    RootfsAccess.releaseShared()
                }
                val source = when {
                    customDns.isNotEmpty() -> "custom DNS"
                    dnsServers.isEmpty() -> "fallback DNS"
                    else -> "Android DNS with fallback"
                }
                lastResolverSummary = "Debian resolver uses $source: ${resolverAddresses(dnsServers, customDns).joinToString()}"
                recordRuntimeEvent(context, lastResolverSummary.orEmpty())
            } catch (error: Exception) {
                Log.w(TAG, "Could not update Debian DNS resolver", error)
                recordRuntimeEvent(context, "Debian resolver update failed: ${error.message ?: error.javaClass.simpleName}")
            } finally {
                pendingResolverUpdates.remove(key)
            }
        }
        refreshRepositoryHostsAsync(context, root)
    }

    private fun refreshRepositoryHostsAsync(context: Context, root: File) {
        val key = root.absolutePath
        if (!pendingHostRefreshes.add(key)) return
        hostRefreshExecutor.execute {
            try {
                if (!RootfsAccess.acquireShared(30_000)) {
                    throw IllegalStateException("Debian rootfs is busy")
                }
                val mappings = try {
                    refreshRepositoryHosts(root)
                } finally {
                    RootfsAccess.releaseShared()
                }
                recordRuntimeEvent(
                    context,
                    "Debian apt repository host mappings: ${mappings.joinToString { "${it.second}=${it.first}" }.ifEmpty { "none resolved" }}"
                )
            } catch (error: Exception) {
                Log.w(TAG, "Could not refresh Debian repository host mappings", error)
                recordRuntimeEvent(context, "Debian repository host refresh failed: ${error.message ?: error.javaClass.simpleName}")
            } finally {
                pendingHostRefreshes.remove(key)
            }
        }
    }

    internal fun refreshRepositoryHosts(root: File): List<Pair<String, String>> {
        val apt = File(root, "etc/apt")
        val hosts = collectRepositoryHosts(root)
        val deadline = System.currentTimeMillis() + HOST_REFRESH_DEADLINE_MS
        val mappings = LinkedHashSet<Pair<String, String>>()
        for (host in hosts) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val lookup = try {
                repositoryDnsExecutor.submit<List<InetAddress>> { resolveRepositoryHost(host) }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                break
            }
            val addresses = try {
                lookup.get(remaining, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                lookup.cancel(true)
                repositoryDnsExecutor.purge()
                break
            } catch (_: Exception) {
                lookup.cancel(true)
                repositoryDnsExecutor.purge()
                emptyList()
            }
            addresses.forEach { address ->
                mappings.add((address.hostAddress ?: address.toString()) to host)
            }
        }
        val hostsFile = File(root, "etc/hosts")
        ElfLinkerPatcher.requireContained(root, hostsFile)
        check(!ElfLinkerPatcher.isSymlink(hostsFile)) {
            "Debian /etc/hosts must not be a symlink"
        }
        val current = if (hostsFile.isFile) hostsFile.readText() else "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n"
        val lines = current.lines()
        val start = lines.indexOf(HOSTS_START)
        val end = lines.indexOf(HOSTS_END)
        val preserved = when {
            start >= 0 && end >= start -> (lines.take(start) + lines.drop(end + 1)).joinToString("\n").trimEnd()
            start >= 0 -> lines.take(start).joinToString("\n").trimEnd()
            end >= 0 -> lines.filterIndexed { index, _ -> index != end }.joinToString("\n").trimEnd()
            else -> current.trimEnd()
        }
        val managed = buildString {
            append(HOSTS_START).append('\n')
            mappings.forEach { (address, host) -> append(address).append(' ').append(host).append('\n') }
            append(HOSTS_END)
        }
        val updated = if (preserved.isEmpty()) "$managed\n" else "$preserved\n$managed\n"
        if (updated != current) FileInstaller.install(hostsFile, updated, 420)
        return mappings.toList()
    }

    internal fun collectRepositoryHosts(root: File): List<String> {
        val apt = File(root, "etc/apt")
        if (!apt.isDirectory || ElfLinkerPatcher.isSymlink(apt)) return emptyList()
        ElfLinkerPatcher.requireContained(root, apt)
        val sourcesDirectory = File(apt, "sources.list.d")
        val candidates = buildList {
            add(File(apt, "sources.list").takeIf { it.isFile })
            if (sourcesDirectory.isDirectory && !ElfLinkerPatcher.isSymlink(sourcesDirectory)) {
                ElfLinkerPatcher.requireContained(root, sourcesDirectory)
                sourcesDirectory.listFiles()
                    ?.filter { it.isFile && (it.extension == "list" || it.extension == "sources") }
                    ?.sortedBy { it.name }
                    ?.forEach(::add)
            }
        }.filterNotNull().take(MAX_SOURCE_FILES)
        val urlPattern = Regex("https?://[^\\s,]+", RegexOption.IGNORE_CASE)
        val hosts = LinkedHashSet<String>()
        var totalBytes = 0
        for (file in candidates) {
            if (hosts.size >= MAX_REPOSITORY_HOSTS || totalBytes >= MAX_SOURCE_TOTAL_BYTES) break
            if (ElfLinkerPatcher.isSymlink(file)) continue
            try {
                ElfLinkerPatcher.requireContained(root, file)
            } catch (_: Exception) {
                continue
            }
            val remaining = minOf(MAX_SOURCE_BYTES, MAX_SOURCE_TOTAL_BYTES - totalBytes)
            val fileBytes = runCatching { file.length() }.getOrDefault(remaining.toLong())
            if (fileBytes > remaining) {
                totalBytes = MAX_SOURCE_TOTAL_BYTES
                break
            }
            totalBytes += fileBytes.toInt()
            val contents = runCatching { readUtf8Bounded(file, remaining) }.getOrNull() ?: continue
            contents.lineSequence()
                .filterNot { it.trimStart().startsWith('#') }
                .flatMap { line -> urlPattern.findAll(line).map { it.value.trimEnd('.', ';') } }
                .mapNotNull { url -> runCatching { URI(url).host?.lowercase() }.getOrNull() }
                .filter { it.isNotBlank() }
                .forEach { host ->
                    if (hosts.size < MAX_REPOSITORY_HOSTS) hosts.add(host)
                }
        }
        return hosts.toList()
    }

    private fun readUtf8Bounded(file: File, limit: Int): String {
        val output = java.io.ByteArrayOutputStream(minOf(limit, 8192))
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, limit - total + 1))
                if (count < 0) break
                total += count
                check(total <= limit) { "Debian apt source exceeds the read limit" }
                output.write(buffer, 0, count)
            }
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun resolveRepositoryHost(host: String): List<InetAddress> {
        val androidAddresses = runCatching {
            InetAddress.getAllByName(host).toList()
        }.getOrDefault(emptyList())
        if (androidAddresses.isNotEmpty()) return androidAddresses

        return DNS_OVER_HTTPS_ENDPOINTS.flatMap { endpoint ->
            listOf("A", "AAAA").flatMap { type ->
                runCatching { queryDnsOverHttps(endpoint, host, type) }.getOrDefault(emptyList())
            }
        }.distinctBy { it.hostAddress }
    }

    private fun queryDnsOverHttps(endpoint: String, host: String, type: String): List<InetAddress> {
        val encodedHost = URLEncoder.encode(host, Charsets.UTF_8.name())
        val separator = if ('?' in endpoint) '&' else '?'
        val connection = (URL("$endpoint${separator}name=$encodedHost&type=$type").openConnection() as HttpsURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/dns-json")
        }
        return try {
            if (connection.responseCode != HttpsURLConnection.HTTP_OK) return emptyList()
            parseDnsJsonRecords(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    internal fun parseDnsJsonAddresses(payload: String): List<Inet4Address> =
        parseDnsJsonRecords(payload).filterIsInstance<Inet4Address>()

    internal fun parseDnsJsonRecords(payload: String): List<InetAddress> {
        val status = Regex("\"Status\"\\s*:\\s*(\\d+)")
            .find(payload)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (status != 0) return emptyList()
        val answers = Regex("\"Answer\"\\s*:\\s*\\[(.*?)\\]", RegexOption.DOT_MATCHES_ALL)
            .find(payload)?.groupValues?.getOrNull(1) ?: return emptyList()
        val recordPattern = Regex("\\{([^{}]*)\\}")
        val typePattern = Regex("\"type\"\\s*:\\s*(\\d+)")
        val dataPattern = Regex("\"data\"\\s*:\\s*\"([^\"]*)\"")
        return recordPattern.findAll(answers).mapNotNull { record ->
            val fields = record.groupValues[1]
            val type = typePattern.find(fields)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val data = dataPattern.find(fields)?.groupValues?.getOrNull(1) ?: return@mapNotNull null
            when (type) {
                1 -> parseIpv4Address(data)
                28 -> parseIpv6Address(data)
                else -> null
            }
        }.distinctBy { it.hostAddress }.toList()
    }

    private fun parseIpv6Address(value: String): Inet6Address? {
        if (value.isEmpty() || value.any { it !in "0123456789abcdefABCDEF:." }) return null
        var normalized = value
        if ('.' in value) {
            val lastColon = value.lastIndexOf(':')
            if (lastColon < 0) return null
            val ipv4 = parseIpv4Address(value.substring(lastColon + 1)) ?: return null
            val octets = ipv4.address
            val high = ((octets[0].toInt() and 0xff) shl 8) or (octets[1].toInt() and 0xff)
            val low = ((octets[2].toInt() and 0xff) shl 8) or (octets[3].toInt() and 0xff)
            normalized = value.substring(0, lastColon + 1) +
                "%04x:%04x".format(java.util.Locale.ROOT, high, low)
        }
        val compression = normalized.indexOf("::")
        if (compression >= 0 && normalized.indexOf("::", compression + 2) >= 0) return null
        val head = if (compression >= 0) normalized.substring(0, compression) else normalized
        val tail = if (compression >= 0) normalized.substring(compression + 2) else ""
        val headGroups = if (head.isEmpty()) emptyList() else head.split(':')
        val tailGroups = if (tail.isEmpty()) emptyList() else tail.split(':')
        val groups = headGroups + tailGroups
        val validGroup = { group: String ->
            group.isNotEmpty() && group.length <= 4 && group.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        }
        if (groups.any { !validGroup(it) }) return null
        val zeros = when {
            compression < 0 -> {
                if (groups.size != 8) return null
                0
            }
            else -> {
                if (groups.size >= 8) return null
                8 - groups.size
            }
        }
        val expanded = headGroups + List(zeros) { "0" } + tailGroups
        val bytes = ByteArray(16)
        for (index in expanded.indices) {
            val group = expanded[index].toInt(16)
            bytes[index * 2] = (group shr 8).toByte()
            bytes[index * 2 + 1] = group.toByte()
        }
        return runCatching { Inet6Address.getByAddress(null, bytes, -1) }.getOrNull()
    }

    private fun parseIpv4Address(value: String): Inet4Address? {
        val octets = value.split('.')
        if (octets.size != 4) return null
        val bytes = ByteArray(4)
        for (index in octets.indices) {
            val octet = octets[index].toIntOrNull()?.takeIf { it in 0..255 } ?: return null
            bytes[index] = octet.toByte()
        }
        return InetAddress.getByAddress(bytes) as? Inet4Address
    }

    internal fun parseCustomDnsServers(value: String): List<String> {
        val entries = value.split(Regex("[,;\\s]+")).filter(String::isNotBlank)
        require(entries.size <= 3) { "at most three DNS addresses are supported" }
        return entries.map { entry ->
            require('%' !in entry) { "scoped IPv6 DNS addresses are not supported" }
            val address = if (':' in entry) {
                parseIpv6Address(entry)
            } else {
                val parts = entry.split('.')
                val octets = parts.map { it.toIntOrNull() }
                val validIpv4 = octets.size == 4 && octets.all { it != null && it in 0..255 }
                if (validIpv4) InetAddress.getByAddress(octets.map { it!!.toByte() }.toByteArray()) else null
            }
            val parsedAddress = requireNotNull(address) {
                "DNS entries must be valid non-local IP addresses"
            }
            require(!parsedAddress.isAnyLocalAddress && !parsedAddress.isLoopbackAddress) {
                "DNS entries must be valid non-local IP addresses"
            }
            parsedAddress.hostAddress?.substringBefore('%')
                ?: error("DNS entry has no textual address")
        }.distinct()
    }

    internal fun isValidHostname(value: String): Boolean {
        val normalized = value.trim().lowercase(java.util.Locale.ROOT)
        return normalized.isEmpty() ||
            (normalized.length <= 253 && Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$").matches(normalized))
    }

    private fun customDnsServers(context: Context): List<String> = runCatching {
        parseCustomDnsServers(PreferenceManager.getDefaultSharedPreferences(context)
            .getString(PREF_CUSTOM_DNS_SERVERS, "").orEmpty())
    }.onFailure { Log.w(TAG, "Ignoring invalid custom DNS settings", it) }.getOrDefault(emptyList())

    private fun configuredHostname(context: Context): String {
        val value = PreferenceManager.getDefaultSharedPreferences(context)
            .getString(PREF_CUSTOM_HOSTNAME, "").orEmpty().trim()
        return value.ifBlank { "localhost" }.lowercase(java.util.Locale.ROOT)
    }

    private inline fun ignoreFailure(action: () -> Unit) {
        try {
            action()
        } catch (_: Exception) {
        }
    }

    private fun updateHostnameFile(root: File, hostname: String) {
        val etc = File(root, "etc")
        if (ElfLinkerPatcher.isSymlink(etc) || !etc.isDirectory) return
        val hostnameFile = File(etc, "hostname")
        if (ElfLinkerPatcher.isSymlink(hostnameFile)) return
        if (!hostnameFile.isFile || runCatching { hostnameFile.readText().trim() }.getOrNull() != hostname) {
            ignoreFailure { FileInstaller.install(hostnameFile, "$hostname\n", 420) }
        }
    }

    private fun updateAndroidHostFile(root: File) {
        val etc = File(root, "etc")
        if (ElfLinkerPatcher.isSymlink(etc) || !etc.isDirectory) return
        val hostFile = File(etc, "miauterm-android-host")
        if (ElfLinkerPatcher.isSymlink(hostFile)) return
        val value = "${Build.MANUFACTURER} ${Build.MODEL}".trim() + "\n"
        if (runCatching { hostFile.readText() }.getOrNull() != value) {
            ignoreFailure { FileInstaller.install(hostFile, value, 420) }
        }
    }

    internal fun resolverAddresses(dnsServers: List<InetAddress>, customDnsServers: List<String> = emptyList()): List<String> {
        if (customDnsServers.isNotEmpty()) return customDnsServers.distinct().take(3)
        val androidServers = dnsServers
            .filterNot { it.isLoopbackAddress || it.isAnyLocalAddress }
            .mapNotNull { it.hostAddress?.substringBefore('%')?.takeIf(String::isNotBlank) }
        return (androidServers.take(1) + FALLBACK_DNS_SERVERS).distinct().take(3)
    }

    internal fun updateResolvConf(
        root: File,
        dnsServers: List<InetAddress>,
        customDnsServers: List<String> = emptyList()
    ): Boolean {
        val etc = File(root, "etc")
        check(!ElfLinkerPatcher.isSymlink(etc) && (etc.isDirectory || etc.mkdirs())) {
            "Could not access Debian /etc for network configuration"
        }
        val resolvConf = File(etc, "resolv.conf")
        if (ElfLinkerPatcher.isSymlink(resolvConf)) {
            Log.i(TAG, "Leaving the user-managed /etc/resolv.conf symlink unchanged")
            return false
        }

        val current = if (resolvConf.isFile) resolvConf.readText() else ""
        val servers = resolverAddresses(dnsServers, customDnsServers)
        val updated = buildString {
            append(if (customDnsServers.isEmpty()) RESOLV_CONF_HEADER else CUSTOM_RESOLV_CONF_HEADER)
            servers.forEach { append("nameserver ").append(it).append('\n') }
            append("options timeout:2 attempts:2\n")
        }
        if (updated == current) return false
        return FileInstaller.install(resolvConf, updated, 420)
    }

    private fun networkDnsServers(context: Context): List<InetAddress> {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val network = connectivity?.activeNetwork ?: return emptyList()
        return connectivity.getLinkProperties(network)?.dnsServers.orEmpty()
    }

    data class LinuxAccount(val name: String, val uid: Int, val gid: Int, val home: String, val shell: String)

    fun accounts(root: File): List<LinuxAccount> {
        val rootCanonical = runCatching { root.canonicalFile }.getOrNull() ?: return emptyList()
        fun guestPath(path: String): File? {
            if (!path.startsWith("/") || path.split('/').any { it == ".." }) return null
            val candidate = runCatching { File(rootCanonical, path.removePrefix("/")).canonicalFile }.getOrNull() ?: return null
            return candidate.takeIf { ElfLinkerPatcher.isContainedInRoot(it, rootCanonical.path) }
        }

        val passwd = File(rootCanonical, "etc/passwd")
        val safePasswd = guestPath("/etc/passwd")?.takeIf { it.isFile && !ElfLinkerPatcher.isSymlink(passwd) }
        val parsed = safePasswd?.let { file -> runCatching { file.readLines().mapNotNull { line ->
            val fields = line.split(':')
            val uid = fields.getOrNull(2)?.toIntOrNull() ?: return@mapNotNull null
            val gid = fields.getOrNull(3)?.toIntOrNull() ?: return@mapNotNull null
            val name = fields.getOrNull(0)?.takeIf { it.matches(Regex("[a-z_][a-z0-9_-]*[$]?")) } ?: return@mapNotNull null
            val home = fields.getOrNull(5)?.takeIf { it.startsWith("/") } ?: return@mapNotNull null
            val shell = fields.getOrNull(6)?.takeIf { it.startsWith("/") } ?: return@mapNotNull null
            val homeDir = guestPath(home)?.takeIf { it.isDirectory } ?: return@mapNotNull null
            val shellFile = guestPath(shell)?.takeIf { it.isFile && it.canExecute() } ?: return@mapNotNull null
            LinuxAccount(name, uid, gid, "/" + homeDir.relativeTo(rootCanonical).invariantSeparatorsPath,
                "/" + shellFile.relativeTo(rootCanonical).invariantSeparatorsPath)
        } }.getOrDefault(emptyList()) }.orEmpty()
        val rootHome = guestPath("/root")?.takeIf { it.isDirectory }?.let {
            "/" + it.relativeTo(rootCanonical).invariantSeparatorsPath
        } ?: "/root"
        return listOf(LinuxAccount("root", 0, 0, rootHome, "/bin/bash")) + parsed.filter {
            it.uid in 1 until 60000 && it.name != "root" &&
                it.shell !in setOf("/bin/false", "/usr/sbin/nologin", "/sbin/nologin")
        }.distinctBy { it.name }
    }

    fun selectedAccount(context: Context, root: File = Environment.getMiautermRoot(context)): LinuxAccount {
        val wanted = PreferenceManager.getDefaultSharedPreferences(context).getString(PREF_LINUX_USER, "")
            ?.trim().orEmpty().ifBlank { "root" }
        return accountByName(root, wanted)
            ?: accounts(root).firstOrNull()
            ?: LinuxAccount("root", 0, 0, "/root", "/bin/bash")
    }

    fun accountByName(root: File, name: String): LinuxAccount? = accounts(root).firstOrNull { it.name == name }

    const val PREF_LINUX_USER = "linux_user"
    const val PREF_SHARED_FOLDER_ACCESS = "shared_folder_access_enabled"

    fun hasSharedFolderPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return AndroidEnvironment.isExternalStorageManager()
        }
        val granted = android.content.pm.PackageManager.PERMISSION_GRANTED
        return context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == granted &&
            context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == granted
    }

    fun isSharedFolderAccessEnabled(context: Context): Boolean {
        if (!hasSharedFolderPermission(context)) return false
        return PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(PREF_SHARED_FOLDER_ACCESS, true)
    }

    private fun publicDirectory(context: Context, name: String): File? {
        if (!isSharedFolderAccessEnabled(context)) return null
        val directory = File(AndroidEnvironment.getExternalStorageDirectory(), name)
        if (!directory.exists() && !directory.mkdirs()) return null
        return directory.takeIf { it.isDirectory && it.canRead() }
    }

    fun environment(context: Context, failsafe: Boolean = false, rootfs: File = Environment.getMiautermRoot(context), accountOverride: LinuxAccount? = null): Array<String> {
        val prootTemp = File(context.cacheDir, "proot-tmp").apply { mkdirs() }
        val tz = java.util.TimeZone.getDefault().id
        val account = accountOverride ?: selectedAccount(context, rootfs)
        return arrayOf(
            "HOME=${account.home}",
            "USER=${account.name}",
            "LOGNAME=${account.name}",
            "HOSTNAME=${configuredHostname(context)}",
            "MIAUTERM_HOSTNAME=${configuredHostname(context)}",
            "MIAUTERM_ANDROID_DEVICE=${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            "SHELL=${account.shell.ifBlank { shellPathWithoutRepair(rootfs)?.let { "/" + it.relativeTo(rootfs).invariantSeparatorsPath } ?: "/bin/sh" }}",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TERM=xterm-256color",
            "COLORTERM=truecolor",
            "LANG=C.UTF-8",
            "LC_ALL=C.UTF-8",
            "DEBIAN_FRONTEND=noninteractive",
            "TMPDIR=/tmp",
            "TZ=$tz",
            "PROOT_LOADER=${prootLoader(context).absolutePath}",
            "PROOT_TMP_DIR=${prootTemp.absolutePath}",
            "MIAUTERM_PROOT_DIAGNOSTICS=${if (diagnosticsEnabled(context)) 1 else 0}"
        ) + if (failsafe) arrayOf("PROOT_NO_SECCOMP=1") else emptyArray()
    }
}
