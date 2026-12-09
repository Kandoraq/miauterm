package salu.Kandoraq.miauterm.runtime

import salu.Kandoraq.Miauterm.BuildConfig

enum class GuestArch(
    val flavor: String,
    val abi: String,
    val displayName: String,
    val rootfsName: String,
    val rootfsAsset: String,
    val portRemapAsset: String,
    val elfClass: Byte,
    val eMachine: Int
) {
    ARM64(
        flavor = "arm64",
        abi = "arm64-v8a",
        displayName = "ARM64",
        rootfsName = "arm64",
        rootfsAsset = "debian-arm64.tar.zst",
        portRemapAsset = "portmap/arm64-v8a/libmiauterm-portmap.so",
        elfClass = 2,
        eMachine = 183
    ),
    ARMV7(
        flavor = "armv7",
        abi = "armeabi-v7a",
        displayName = "ARM32",
        rootfsName = "armhf",
        rootfsAsset = "debian-armhf.tar.zst",
        portRemapAsset = "portmap/armeabi-v7a/libmiauterm-portmap.so",
        elfClass = 1,
        eMachine = 40
    ),
    X86_64(
        flavor = "x64",
        abi = "x86_64",
        displayName = "x86_64",
        rootfsName = "amd64",
        rootfsAsset = "debian-amd64.tar.zst",
        portRemapAsset = "portmap/x86_64/libmiauterm-portmap.so",
        elfClass = 2,
        eMachine = 62
    );

    fun matchesElfHeader(header: ByteArray): Boolean {
        if (header.size < 20) return false
        if (header[0] != 0x7f.toByte() || header[1] != 'E'.code.toByte() ||
            header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()
        ) return false
        if (header[4] != elfClass || header[5] != 1.toByte()) return false
        val machine = (header[18].toInt() and 0xFF) or ((header[19].toInt() and 0xFF) shl 8)
        return machine == eMachine
    }

    companion object {
        val current: GuestArch by lazy {
            entries.firstOrNull { it.flavor == BuildConfig.GUEST_ARCH }
                ?: error("Unsupported guest architecture in this build: ${BuildConfig.GUEST_ARCH}")
        }
    }
}
