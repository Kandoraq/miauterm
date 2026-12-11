package salu.Kandoraq.miauterm.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import salu.Kandoraq.Miauterm.BuildConfig
import java.io.File

class DebianRuntimeRootfsTest {
    @Test
    fun generatedReadmeMatchesTheCurrentBuildAndNetworkBehavior() {
        val contents = DebianRuntime.managedReadmeContents()

        assertTrue(contents.contains(BuildConfig.VERSION_NAME))
        assertFalse(contents.contains("0.1.6-coral"))
        assertTrue(contents.contains("does not install SSH packages automatically"))
        assertTrue(contents.contains("checks GitHub Releases once a day"))
    }

    @Test
    fun existingRootfsProbeDoesNotMigrateOrDeleteLegacyFiles() {
        val root = createValidRootfs()
        try {
            val extra = File(root, "root/.cortex/extra.txt")
            extra.parentFile!!.mkdirs()
            extra.writeText("keep until confirmed")

            assertTrue(DebianRuntime.existingRootfsStructureUsable(root))
            assertTrue(extra.isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun prepareHomeRejectsAnEscapingRootHomeSymlinkBeforeTouchingItsContents() {
        val root = createValidRootfs()
        val outside = createValidRootfs()
        try {
            val home = File(root, "root")
            home.deleteRecursively()
            java.nio.file.Files.createSymbolicLink(home.toPath(), outside.toPath())
            val sentinel = File(outside, "root/android/keep.txt")
            sentinel.parentFile!!.mkdirs()
            sentinel.writeText("keep")

            try {
                DebianRuntime.prepareHome(root)
                fail("An /root symlink escaping Debian must be rejected")
            } catch (_: IllegalArgumentException) {
            } catch (_: IllegalStateException) {
            }
            assertTrue(sentinel.isFile)
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun legacyConfigMigrationSkipsSymlinkSourcesAndDestinations() {
        val root = createValidRootfs()
        val outside = kotlin.io.path.createTempFile("miauterm-outside", ".txt").toFile().apply { writeText("private") }
        try {
            val legacy = File(root, "root/.cortex").apply { mkdirs() }
            val config = File(root, "root/.config/miauterm").apply { mkdirs() }
            java.nio.file.Files.createSymbolicLink(File(legacy, "keys").toPath(), outside.toPath())
            File(legacy, "keys.example").writeText("[\"ESC\"]")
            val destinationOutside = kotlin.io.path.createTempFile("miauterm-destination", ".txt").toFile().apply { writeText("keep") }
            java.nio.file.Files.createSymbolicLink(File(config, "font.ttf").toPath(), destinationOutside.toPath())
            File(legacy, "font.ttf").writeText("not a font")

            DebianRuntime.migrateLegacyConfigFiles(root, legacy, config)

            assertFalse(File(config, "keys").exists() || ElfLinkerPatcher.isSymlink(File(config, "keys")))
            assertTrue(File(config, "keys.example").readText().contains("ESC"))
            assertTrue(ElfLinkerPatcher.isSymlink(File(config, "font.ttf")))
            assertTrue(outside.readText() == "private")
            assertTrue(destinationOutside.readText() == "keep")
        } finally {
            root.deleteRecursively()
            outside.delete()
        }
    }

    @Test
    fun promptHookIsInstalledAfterUserRcAndRemainsIdempotent() {
        val root = createValidRootfs()
        try {
            val home = File(root, "home/guest").apply { mkdirs() }
            val bashrc = File(home, ".bashrc").apply { writeText("PROMPT_COMMAND='user_prompt'\n") }

            assertTrue(DebianRuntime.ensurePromptHookAfterUserRc(root, home))
            val firstInstall = bashrc.readText()
            assertTrue(firstInstall.contains("PROMPT_COMMAND='user_prompt'"))
            assertTrue(firstInstall.trimEnd().endsWith("# <<< Miauterm working directory hook <<<"))
            assertFalse(DebianRuntime.ensurePromptHookAfterUserRc(root, home))
            assertEquals(firstInstall, bashrc.readText())

            bashrc.appendText("PROMPT_COMMAND='later_user_prompt'\n")
            assertTrue(DebianRuntime.ensurePromptHookAfterUserRc(root, home))
            val updated = bashrc.readText()
            assertTrue(updated.indexOf("later_user_prompt") < updated.lastIndexOf("# >>> Miauterm working directory hook >>>"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun promptHookDoesNotFollowASymlinkedUserBashrc() {
        val root = createValidRootfs()
        val outside = kotlin.io.path.createTempFile("miauterm-bashrc", ".txt").toFile().apply {
            writeText("PROMPT_COMMAND='outside'\n")
        }
        try {
            val home = File(root, "home/guest").apply { mkdirs() }
            java.nio.file.Files.createSymbolicLink(File(home, ".bashrc").toPath(), outside.toPath())

            assertFalse(DebianRuntime.ensurePromptHookAfterUserRc(root, home))
            assertEquals("PROMPT_COMMAND='outside'\n", outside.readText())
        } finally {
            root.deleteRecursively()
            outside.delete()
        }
    }

    @Test
    fun forcedResetDoesNotReuseAHealthyMatchingRootfs() {
        assertFalse(DebianRuntime.shouldReuseRootfs(force = true, rootfsWorks = true, versionMatches = true))
    }

    @Test
    fun matchingHealthyRootfsIsReusedOnlyWhenResetWasNotRequested() {
        assertTrue(DebianRuntime.shouldReuseRootfs(force = false, rootfsWorks = true, versionMatches = true))
        assertFalse(DebianRuntime.shouldReuseRootfs(force = false, rootfsWorks = false, versionMatches = true))
        assertFalse(DebianRuntime.shouldReuseRootfs(force = false, rootfsWorks = true, versionMatches = false))
    }

    @Test
    fun rejectsTruncatedAccountAndPackageCommands() {
        val root = createValidRootfs()
        try {
            File(root, "usr/sbin/useradd").writeText("\n")

            try {
                DebianRuntime.verifyRootfs(root)
                fail("A truncated useradd binary must invalidate the rootfs")
            } catch (error: IllegalStateException) {
                assertTrue(error.message.orEmpty().contains("/usr/sbin/useradd"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsAccountHomesThatEscapeTheRootfs() {
        val root = createValidRootfs()
        try {
            File(root, "etc/passwd").writeText(
                "root:x:0:0:root:/root:/bin/bash\n" +
                    "guest:x:1000:1000:guest:/../../data/data/private:/bin/bash\n"
            )

            assertNull(DebianRuntime.accountByName(root, "guest"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun acceptsCompleteAccountAndPackageCommands() {
        val root = createValidRootfs()
        try {
            DebianRuntime.verifyRootfs(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun createValidRootfs(): File {
        val root = kotlin.io.path.createTempDirectory("miauterm-rootfs-test").toFile()
        File(root, "etc").apply { mkdirs() }
        File(root, "etc/os-release").writeText("ID=debian\n")
        File(root, "etc/debian_version").writeText("13\n")
        File(root, "root").mkdirs()
        File(root, "bin").apply { mkdirs(); resolve("placeholder").writeText("") }
        File(root, "sbin").apply { mkdirs(); resolve("placeholder").writeText("") }

        listOf(
            "usr/bin/bash",
            "usr/bin/passwd",
            "usr/sbin/useradd",
            "usr/sbin/groupadd",
            "usr/sbin/userdel",
            "usr/sbin/usermod",
            "usr/bin/chown",
            "usr/bin/dpkg",
            "usr/bin/apt",
            "usr/bin/apt-get"
        ).forEach { path ->
            val command = File(root, path)
            requireNotNull(command.parentFile).mkdirs()
            val elf = ByteArray(4096)
            elf[0] = 0x7f
            elf[1] = 'E'.code.toByte()
            elf[2] = 'L'.code.toByte()
            elf[3] = 'F'.code.toByte()
            elf[4] = GuestArch.current.elfClass
            elf[5] = 1
            elf[18] = (GuestArch.current.eMachine and 0xFF).toByte()
            elf[19] = ((GuestArch.current.eMachine shr 8) and 0xFF).toByte()
            command.writeBytes(elf)
            command.setExecutable(true)
        }
        return root
    }
}
