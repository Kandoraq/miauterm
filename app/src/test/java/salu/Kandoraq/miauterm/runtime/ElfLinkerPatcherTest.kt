package salu.Kandoraq.miauterm.runtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ElfLinkerPatcherTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildElf64(
        eMachine: Int = 183,
        ePhoff: Long = 64L,
        ePhentsize: Int = 56,
        ePhnum: Int = 1,
        segments: List<Triple<Int, Int, ByteArray>>
    ): ByteArray {
        val maxEnd = segments.maxOfOrNull { it.second + it.third.size } ?: 256
        val totalSize = maxOf(256, maxEnd)
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)

        buf.put(0, 0x7f.toByte())
        buf.put(1, 'E'.code.toByte())
        buf.put(2, 'L'.code.toByte())
        buf.put(3, 'F'.code.toByte())
        buf.put(4, 2.toByte())
        buf.put(5, 1.toByte())
        buf.put(6, 1.toByte())

        buf.putShort(16, 3.toShort())
        buf.putShort(18, eMachine.toShort())
        buf.putInt(20, 1)
        buf.putLong(32, ePhoff)
        buf.putShort(52, 64.toShort())
        buf.putShort(54, ePhentsize.toShort())
        buf.putShort(56, ePhnum.toShort())

        if (ePhoff >= 0 && ePhentsize >= 56 && ePhoff + ePhnum.toLong() * ePhentsize.toLong() <= totalSize) {
            segments.forEachIndexed { idx, (pFlags, offset, payload) ->
                if (idx < ePhnum) {
                    val phPos = (ePhoff + idx * ePhentsize).toInt()
                    buf.putInt(phPos + 0, 1)
                    buf.putInt(phPos + 4, pFlags)
                    buf.putLong(phPos + 8, offset.toLong())
                    buf.putLong(phPos + 16, offset.toLong())
                    buf.putLong(phPos + 24, offset.toLong())
                    buf.putLong(phPos + 32, payload.size.toLong())
                    buf.putLong(phPos + 40, payload.size.toLong())
                    buf.putLong(phPos + 48, 0x1000L)
                }
                val arr = buf.array()
                payload.copyInto(arr, destinationOffset = offset)
            }
        }
        return buf.array()
    }

    @Test
    fun patchDynamicLinker_patchesAarch64SyscallsInExecutablePtLoadSegment() {
        val movX8_99 = byteArrayOf(0x68, 0x0c, 0x80.toByte(), 0xd2.toByte())
        val movX8_435 = byteArrayOf(0x68, 0x36, 0x80.toByte(), 0xd2.toByte())
        val movX8_293 = byteArrayOf(0xa8.toByte(), 0x24, 0x80.toByte(), 0xd2.toByte())
        val svc0 = byteArrayOf(0x01, 0x00, 0x00, 0xd4.toByte())
        val nop = byteArrayOf(0x1f, 0x20, 0x03, 0xd5.toByte())
        val movnX0_37 = byteArrayOf(0xa0.toByte(), 0x04, 0x80.toByte(), 0x92.toByte())

        val codePayload = movX8_99 + svc0 + movX8_435 + svc0 + movX8_293 + svc0
        val elfBytes = buildElf64(
            segments = listOf(Triple(0x5 , 0x80, codePayload))
        )

        val file = File(tempFolder.root, "ld-2.39.so")
        file.writeBytes(elfBytes)

        ElfLinkerPatcher.patchDynamicLinker(file)

        val patched = file.readBytes()
        assertArrayEquals(
            "set_robust_list svc #0 must be patched to nop",
            nop,
            patched.sliceArray(0x84 until 0x88)
        )
        assertArrayEquals(
            "clone3 svc #0 must be patched to movn x0, #37",
            movnX0_37,
            patched.sliceArray(0x8c until 0x90)
        )
        assertArrayEquals(
            "rseq svc #0 must be patched to movn x0, #37",
            movnX0_37,
            patched.sliceArray(0x94 until 0x98)
        )
    }

    @Test
    fun patchDynamicLinker_patchesArm32SyscallsInExecutablePtLoadSegment() {
        val totalSize = 256
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0, 0x7f.toByte())
        buf.put(1, 'E'.code.toByte())
        buf.put(2, 'L'.code.toByte())
        buf.put(3, 'F'.code.toByte())
        buf.put(4, 1.toByte())
        buf.put(5, 1.toByte())
        buf.put(6, 1.toByte())
        buf.putShort(16, 3.toShort())
        buf.putShort(18, 40.toShort())
        buf.putInt(20, 1)
        buf.putInt(28, 52)
        buf.putShort(40, 52.toShort())
        buf.putShort(42, 32.toShort())
        buf.putShort(44, 1.toShort())

        val movwR7_338 = byteArrayOf(0x52, 0x71, 0x00, 0xe3.toByte())
        val movwR7_435 = byteArrayOf(0xb3.toByte(), 0x71, 0x00, 0xe3.toByte())
        val svcArm = byteArrayOf(0x00, 0x00, 0x00, 0xef.toByte())
        val nopArm = byteArrayOf(0x00, 0xf0.toByte(), 0x20, 0xe3.toByte())
        val mvnR0_37 = byteArrayOf(0x25, 0x00, 0xe0.toByte(), 0xe3.toByte())
        val payload = movwR7_338 + svcArm + movwR7_435 + svcArm

        buf.putInt(52 + 0, 1)
        buf.putInt(52 + 4, 0x80)
        buf.putInt(52 + 8, 0x80)
        buf.putInt(52 + 12, 0x80)
        buf.putInt(52 + 16, payload.size)
        buf.putInt(52 + 20, payload.size)
        buf.putInt(52 + 24, 0x5)
        buf.putInt(52 + 28, 0x1000)
        payload.copyInto(buf.array(), destinationOffset = 0x80)

        val file = File(tempFolder.root, "ld-linux-armhf.so.3")
        file.writeBytes(buf.array())

        ElfLinkerPatcher.patchDynamicLinker(file)

        val patched = file.readBytes()
        assertArrayEquals(nopArm, patched.sliceArray(0x84 until 0x88))
        assertArrayEquals(mvnR0_37, patched.sliceArray(0x8c until 0x90))
    }

    @Test
    fun patchDynamicLinker_patchesArmThumb2InlineAndBlDoSyscallSequences() {
        val totalSize = 512
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0, 0x7f.toByte())
        buf.put(1, 'E'.code.toByte())
        buf.put(2, 'L'.code.toByte())
        buf.put(3, 'F'.code.toByte())
        buf.put(4, 1.toByte())
        buf.put(5, 1.toByte())
        buf.put(6, 1.toByte())
        buf.putShort(16, 3.toShort())
        buf.putShort(18, 40.toShort())
        buf.putInt(20, 1)
        buf.putInt(28, 52)
        buf.putShort(40, 52.toShort())
        buf.putShort(42, 32.toShort())
        buf.putShort(44, 1.toShort())

        buf.putInt(52 + 0, 1)
        buf.putInt(52 + 4, 0x80)
        buf.putInt(52 + 8, 0x80)
        buf.putInt(52 + 12, 0x80)
        buf.putInt(52 + 16, 0x100)
        buf.putInt(52 + 20, 0x100)
        buf.putInt(52 + 24, 0x5)
        buf.putInt(52 + 28, 0x1000)

        val arr = buf.array()

        byteArrayOf(0x40, 0xf2.toByte(), 0x52, 0x17, 0x00, 0xdf.toByte()).copyInto(arr, 0x82)

        byteArrayOf(0x40, 0xf2.toByte(), 0xb3.toByte(), 0x17, 0x00, 0xdf.toByte()).copyInto(arr, 0x90)

        byteArrayOf(0x40, 0xf2.toByte(), 0x8e.toByte(), 0x17, 0x00, 0xdf.toByte()).copyInto(arr, 0xa0)

        val libcDoSyscallStub = byteArrayOf(
            0x80.toByte(), 0xb5.toByte(),
            0x67, 0x46,
            0x00, 0xdf.toByte(),
            0x80.toByte(), 0xbd.toByte()
        )
        libcDoSyscallStub.copyInto(arr, 0x100)

        fun encodeThumbBl(fromOffset: Int, targetOffset: Int): ByteArray {
            val rel = targetOffset - (fromOffset + 4)
            val s = (rel ushr 24) and 1
            val i1 = (rel ushr 23) and 1
            val i2 = (rel ushr 22) and 1
            val j1 = (i1 xor 1) xor s
            val j2 = (i2 xor 1) xor s
            val imm10 = (rel ushr 12) and 0x3ff
            val imm11 = (rel ushr 1) and 0x7ff
            val hw1 = 0xf000 or (s shl 10) or imm10
            val hw2 = 0xd000 or (j1 shl 13) or (j2 shl 11) or imm11
            return byteArrayOf(
                (hw1 and 0xff).toByte(),
                ((hw1 ushr 8) and 0xff).toByte(),
                (hw2 and 0xff).toByte(),
                ((hw2 ushr 8) and 0xff).toByte()
            )
        }

        byteArrayOf(0x4f, 0xf4.toByte(), 0xa9.toByte(), 0x7c).copyInto(arr, 0xb0)
        encodeThumbBl(0xb4, 0x100).copyInto(arr, 0xb4)

        byteArrayOf(0x4f, 0xf4.toByte(), 0xc7.toByte(), 0x7c).copyInto(arr, 0xc0)
        encodeThumbBl(0xc4, 0x100).copyInto(arr, 0xc4)

        byteArrayOf(0x00, 0xbf.toByte(), 0x70, 0x47).copyInto(arr, 0x120)
        byteArrayOf(0x4f, 0xf4.toByte(), 0xa9.toByte(), 0x7c).copyInto(arr, 0xd0)
        val blToNonStub = encodeThumbBl(0xd4, 0x120)
        blToNonStub.copyInto(arr, 0xd4)

        val file = File(tempFolder.root, "libc.so.6")
        file.writeBytes(arr)

        ElfLinkerPatcher.patchDynamicLinker(file)

        val patched = file.readBytes()

        assertArrayEquals(
            "Thumb-2 set_robust_list svc #0 must become Thumb nop (00 bf)",
            byteArrayOf(0x40, 0xf2.toByte(), 0x52, 0x17, 0x00, 0xbf.toByte()),
            patched.sliceArray(0x82 until 0x88)
        )

        val thumbEnosys6 = byteArrayOf(0x6f, 0xf0.toByte(), 0x25, 0x00, 0x00, 0xbf.toByte())
        assertArrayEquals(
            "Thumb-2 clone3 movw+svc must become mvn.w r0, #37; nop",
            thumbEnosys6,
            patched.sliceArray(0x90 until 0x96)
        )

        assertArrayEquals(
            "Thumb-2 rseq movw+svc must become mvn.w r0, #37; nop",
            thumbEnosys6,
            patched.sliceArray(0xa0 until 0xa6)
        )

        assertArrayEquals(
            "Thumb-2 BL __libc_do_syscall for set_robust_list must become mov.w r0, #0",
            byteArrayOf(0x4f, 0xf0.toByte(), 0x00, 0x00),
            patched.sliceArray(0xb4 until 0xb8)
        )

        assertArrayEquals(
            "Thumb-2 BL __libc_do_syscall for rseq must become mvn.w r0, #37",
            byteArrayOf(0x6f, 0xf0.toByte(), 0x25, 0x00),
            patched.sliceArray(0xc4 until 0xc8)
        )

        assertArrayEquals(
            "Shared __libc_do_syscall stub must remain intact",
            libcDoSyscallStub,
            patched.sliceArray(0x100 until 0x108)
        )

        assertArrayEquals(
            "BL to non-stub target must remain untouched",
            blToNonStub,
            patched.sliceArray(0xd4 until 0xd8)
        )
    }

    @Test
    fun patchDynamicLinker_doesNotModifyNonExecutablePtLoadSegment() {
        val movX8_435 = byteArrayOf(0x68, 0x36, 0x80.toByte(), 0xd2.toByte())
        val svc0 = byteArrayOf(0x01, 0x00, 0x00, 0xd4.toByte())
        val nop = byteArrayOf(0x1f, 0x20, 0x03, 0xd5.toByte())

        val execPayload = nop + nop
        val rodataPayload = movX8_435 + svc0

        val elfBytes = buildElf64(
            ePhnum = 2,
            segments = listOf(
                Triple(0x5 , 0xc0, execPayload),
                Triple(0x4 , 0xe0, rodataPayload)
            )
        )

        val file = File(tempFolder.root, "libc.so.6")
        file.writeBytes(elfBytes)

        ElfLinkerPatcher.patchDynamicLinker(file)

        val after = file.readBytes()
        assertArrayEquals(
            "Bytes in non-executable PT_LOAD segment must remain untouched",
            rodataPayload,
            after.sliceArray(0xe0 until 0xe8)
        )
        assertArrayEquals(elfBytes, after)
    }

    @Test
    fun patchDynamicLinker_ignoresLinkerTextScriptAndWrongArchitecture() {
        val ldScript = File(tempFolder.root, "libc.so")
        val scriptBytes = (
            "/* GNU ld script */\n" +
                "OUTPUT_FORMAT(elf64-littleaarch64)\n" +
                "GROUP ( /lib/aarch64-linux-gnu/libc.so.6 /usr/lib/aarch64-linux-gnu/libc_nonshared.a )\n"
            ).toByteArray(Charsets.UTF_8)
        ldScript.writeBytes(scriptBytes)

        ElfLinkerPatcher.patchDynamicLinker(ldScript)
        assertArrayEquals("GNU ld text script must not be modified", scriptBytes, ldScript.readBytes())

        val movX8_435 = byteArrayOf(0x68, 0x36, 0x80.toByte(), 0xd2.toByte())
        val svc0 = byteArrayOf(0x01, 0x00, 0x00, 0xd4.toByte())
        val x86Elf = buildElf64(
            eMachine = 62,
            segments = listOf(Triple(0x5, 0x80, movX8_435 + svc0))
        )
        val x86File = File(tempFolder.root, "libc-x86_64.so")
        x86File.writeBytes(x86Elf)

        ElfLinkerPatcher.patchDynamicLinker(x86File)
        assertArrayEquals("Wrong e_machine ELF must not be modified", x86Elf, x86File.readBytes())
    }

    @Test
    fun patchDynamicLinker_rejectsMalformedProgramHeaderTable() {
        val movX8_435 = byteArrayOf(0x68, 0x36, 0x80.toByte(), 0xd2.toByte())
        val svc0 = byteArrayOf(0x01, 0x00, 0x00, 0xd4.toByte())

        val badPhentsizeElf = buildElf64(
            ePhentsize = 16,
            segments = listOf(Triple(0x5, 0x80, movX8_435 + svc0))
        )
        val badPhentsizeFile = File(tempFolder.root, "ld-bad-phentsize.so")
        badPhentsizeFile.writeBytes(badPhentsizeElf)
        ElfLinkerPatcher.patchDynamicLinker(badPhentsizeFile)
        assertArrayEquals(badPhentsizeElf, badPhentsizeFile.readBytes())

        val badPhoffElf = buildElf64(
            ePhoff = 4096L,
            segments = listOf(Triple(0x5, 0x80, movX8_435 + svc0))
        )
        val badPhoffFile = File(tempFolder.root, "ld-bad-phoff.so")
        badPhoffFile.writeBytes(badPhoffElf)
        ElfLinkerPatcher.patchDynamicLinker(badPhoffFile)
        assertArrayEquals(badPhoffElf, badPhoffFile.readBytes())
    }

    @Test
    fun findDynamicLinker_findsTheX86_64Linker() {
        val root = tempFolder.newFolder("root_x86_64")
        val linker = File(root, "lib64/ld-linux-x86-64.so.2").apply {
            parentFile?.mkdirs()
            writeText("elf")
        }

        assertEquals(linker, ElfLinkerPatcher.findDynamicLinker(root))
    }

    @Test
    fun patchAllDynamicLinkers_patchesTheLibcOfTheMultiarchDirectory() {
        val rootDir = tempFolder.newFolder("miauterm_root_multiarch")
        val movX8_435 = byteArrayOf(0x68, 0x36, 0x80.toByte(), 0xd2.toByte())
        val svc0 = byteArrayOf(0x01, 0x00, 0x00, 0xd4.toByte())
        val unpatchedElf = buildElf64(segments = listOf(Triple(0x5, 0x80, movX8_435 + svc0)))

        val libc = File(rootDir, "usr/lib/aarch64-linux-gnu/libc.so.6").apply {
            parentFile?.mkdirs()
            writeBytes(unpatchedElf)
        }

        val elsewhere = File(rootDir, "usr/share/doc/libc6/libc.so.6").apply {
            parentFile?.mkdirs()
            writeBytes(unpatchedElf)
        }

        ElfLinkerPatcher.patchAllDynamicLinkers(rootDir)

        assertFalse("the libc in usr/lib/<triplet> is patched", libc.readBytes().contentEquals(unpatchedElf))
        assertArrayEquals(unpatchedElf, elsewhere.readBytes())
    }

    @Test
    fun patchAllDynamicLinkers_enforcesCanonicalRootContainment() {
        val rootDir = tempFolder.newFolder("miauterm_root")
        val outsideDir = tempFolder.newFolder("outside_dir")

        val movX8_435 = byteArrayOf(0x68, 0x36, 0x80.toByte(), 0xd2.toByte())
        val svc0 = byteArrayOf(0x01, 0x00, 0x00, 0xd4.toByte())
        val unpatchedElf = buildElf64(
            segments = listOf(Triple(0x5, 0x80, movX8_435 + svc0))
        )

        val outsideTarget = File(outsideDir, "libc-2.39.so")
        outsideTarget.writeBytes(unpatchedElf)

        val rootCanonical = rootDir.canonicalFile.path
        assertFalse(
            "Outside file must not be considered contained in root",
            ElfLinkerPatcher.isContainedInRoot(outsideTarget, rootCanonical)
        )

        val insideDir = File(rootDir, "usr/lib").apply { mkdirs() }
        val insideFile = File(insideDir, "ld-linux-aarch64.so.1")
        assertTrue(
            "Inside file must be considered contained in root",
            ElfLinkerPatcher.isContainedInRoot(insideFile, rootCanonical)
        )

        val symlinkCreated = ElfLinkerPatcher.createSymlink(
            outsideTarget.absolutePath,
            File(insideDir, "libc.so.6")
        )
        if (symlinkCreated) {
            ElfLinkerPatcher.patchAllDynamicLinkers(rootDir)
            assertArrayEquals(
                "Symlink target outside root must never be patched",
                unpatchedElf,
                outsideTarget.readBytes()
            )
        }
    }
}
