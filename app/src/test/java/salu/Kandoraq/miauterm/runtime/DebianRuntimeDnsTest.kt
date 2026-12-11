package salu.Kandoraq.miauterm.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import android.system.Os

class DebianRuntimeDnsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun writesAndroidDnsServersIntoAnEmptyDebianResolverFile() {
        val root = temporaryFolder.newFolder("debian")
        val resolvConf = File(root, "etc/resolv.conf").apply {
            requireNotNull(parentFile).mkdirs()
            writeText("")
        }

        assertTrue(DebianRuntime.updateResolvConf(root, listOf(InetAddress.getByName("192.0.2.53"))))
        assertEquals(
            "# Managed by Miauterm. Android DNS with public fallback.\n" +
                "nameserver 192.0.2.53\n" +
                "nameserver 1.1.1.1\n" +
                "nameserver 8.8.8.8\n" +
                "options timeout:2 attempts:2\n",
            resolvConf.readText()
        )
    }

    @Test
    fun refreshesManagedDnsAndReplacesStaleResolverFiles() {
        val root = temporaryFolder.newFolder("debian")
        val resolvConf = File(root, "etc/resolv.conf").apply {
            requireNotNull(parentFile).mkdirs()
            writeText("")
        }
        val firstServer = InetAddress.getByName("192.0.2.53")
        val secondServer = InetAddress.getByName("192.0.2.54")

        assertTrue(DebianRuntime.updateResolvConf(root, listOf(firstServer)))
        assertTrue(DebianRuntime.updateResolvConf(root, listOf(secondServer)))
        assertTrue(resolvConf.readText().contains("nameserver 192.0.2.54\n"))

        resolvConf.writeText("nameserver 9.9.9.9\n")
        assertTrue(DebianRuntime.updateResolvConf(root, listOf(firstServer)))
        assertTrue(resolvConf.readText().contains("nameserver 192.0.2.53\n"))
        assertFalse(resolvConf.readText().contains("nameserver 9.9.9.9"))
    }

    @Test
    fun writesFallbackDnsServersWhenAndroidHasNoDnsServers() {
        val root = temporaryFolder.newFolder("debian")
        val resolvConf = File(root, "etc/resolv.conf").apply {
            requireNotNull(parentFile).mkdirs()
            writeText("")
        }

        assertTrue(DebianRuntime.updateResolvConf(root, emptyList()))
        assertTrue(resolvConf.readText().contains("nameserver 1.1.1.1\n"))
        assertTrue(resolvConf.readText().contains("nameserver 8.8.8.8\n"))
    }

    @Test
    fun procStatParserHandlesClosingParenthesesInsideCommandNames() {
        val fields = MutableList(20) { "0" }
        fields[0] = "S"
        fields[1] = "77"
        fields[19] = "123456"

        assertEquals(77 to "123456", DebianRuntime.parseProcStat("123 (worker ) with parens) ${fields.joinToString(" ")}"))
    }

    @Test
    fun repositoryHostCollectionSkipsSymlinksAndCapsDiscoveredHosts() {
        val root = temporaryFolder.newFolder("debian")
        val apt = File(root, "etc/apt").apply { mkdirs() }
        val sources = File(apt, "sources.list.d").apply { mkdirs() }
        File(apt, "sources.list").writeText("deb https://valid.example/debian stable main\n")
        val outside = temporaryFolder.newFile("outside.list").apply {
            writeText("deb https://outside.example/debian stable main\n")
        }
        File(sources, "00-outside.list").apply {
            if (!runCatching { Os.symlink(outside.absolutePath, absolutePath) }.isSuccess) throw AssertionError("Could not create symlink fixture")
        }
        repeat(70) { index ->
            File(sources, "%03d.list".format(index)).writeText(
                "deb https://repo$index.example/debian stable main\n"
            )
        }

        val hosts = DebianRuntime.collectRepositoryHosts(root)

        assertEquals(64, hosts.size)
        assertTrue("valid.example" in hosts)
        assertFalse("outside.example" in hosts)
    }

    @Test
    fun parsesIpv4AnswersFromDnsOverHttpsJson() {
        val addresses = DebianRuntime.parseDnsJsonAddresses(
            """{"Status":0,"Answer":[{"type":5,"data":"debian.map.example."},{"type":28,"data":"2001:db8::1"},{"type":1,"data":"151.101.2.132"},{"type":1,"data":"not-an-ip"}]}"""
        )

        assertEquals(listOf("151.101.2.132"), addresses.map { it.hostAddress })
    }
}
