package io.yonuxos.runtime

/**
 * 4-Tier GPU acceleration selector with strict Bionic vs Glibc ABI separation.
 */
object GpuCapabilityProber {
    const val VENDOR_QUALCOMM = 0x5143u
    const val VENDOR_ARM_MALI = 0x13B5u
    const val VENDOR_SAMSUNG = 0x144Du

    enum class GpuTier(val id: String, val label: String) {
        TIER1_TURNIP_KGSL("turnip", "Tier 1: Turnip KGSL Direct + Zink"),
        TIER2A_VULKAN_PROXY("vkproxy", "Tier 2A: Host Vulkan Proxy + Zink"),
        TIER2B_VIRGL("virgl", "Tier 2B: VirGL Native Host (OpenGL)"),
        TIER3_SOFTWARE("software", "Tier 3: Lavapipe / LLVMpipe (Safe Mode)")
    }

    data class GpuProbeResult(
        val available: Boolean,
        val hasKgsl: Boolean,
        val hasDmaHeap: Boolean,
        val vendorId: UInt,
        val apiMajor: Int,
        val apiMinor: Int,
        val deviceName: String
    )

    data class GpuSelection(
        val tier: GpuTier,
        val env: Map<String, String>,
        val reason: String
    )

    fun selectTier(
        probe: GpuProbeResult,
        glibcPrefix: String,
        tmpDir: String,
        overrideTier: String = "auto"
    ): GpuSelection {
        val forced = when (overrideTier.lowercase()) {
            "turnip" -> GpuTier.TIER1_TURNIP_KGSL
            "vkproxy" -> GpuTier.TIER2A_VULKAN_PROXY
            "virgl" -> GpuTier.TIER2B_VIRGL
            "software" -> GpuTier.TIER3_SOFTWARE
            else -> null
        }

        val (tier, reason) = if (forced != null) {
            forced to "User override (--gpu=$overrideTier)"
        } else if (probe.hasKgsl && (probe.vendorId == VENDOR_QUALCOMM || probe.deviceName.contains("Adreno", ignoreCase = true))) {
            GpuTier.TIER1_TURNIP_KGSL to "Qualcomm Adreno with accessible /dev/kgsl-3d0"
        } else if (probe.available && (probe.apiMajor > 1 || (probe.apiMajor == 1 && probe.apiMinor >= 2))) {
            GpuTier.TIER2A_VULKAN_PROXY to "Host Vulkan ${probe.apiMajor}.${probe.apiMinor} (${probe.deviceName})"
        } else if (probe.available || probe.vendorId == VENDOR_ARM_MALI) {
            GpuTier.TIER2B_VIRGL to "Fallback OpenGL host bridge for ${probe.deviceName}"
        } else {
            GpuTier.TIER3_SOFTWARE to "No hardware GPU detected; safe software fallback"
        }

        val env = when (tier) {
            GpuTier.TIER1_TURNIP_KGSL -> mapOf(
                "VK_ICD_FILENAMES" to "$glibcPrefix/share/vulkan/icd.d/freedreno_icd.aarch64.json",
                "MESA_LOADER_DRIVER_OVERRIDE" to "zink",
                "GALLIUM_DRIVER" to "zink",
                "TU_DEBUG" to "noconform"
            )
            GpuTier.TIER2A_VULKAN_PROXY -> mapOf(
                "VK_ICD_FILENAMES" to "$glibcPrefix/share/vulkan/icd.d/vkproxy_icd.aarch64.json",
                "VKPROXY_SOCKET" to "$tmpDir/vkproxy.sock",
                "MESA_LOADER_DRIVER_OVERRIDE" to "zink",
                "GALLIUM_DRIVER" to "zink"
            )
            GpuTier.TIER2B_VIRGL -> mapOf(
                "GALLIUM_DRIVER" to "virpipe",
                "VTEST_SOCKET_NAME" to "$tmpDir/virgl.sock"
            )
            GpuTier.TIER3_SOFTWARE -> mapOf(
                "VK_ICD_FILENAMES" to "$glibcPrefix/share/vulkan/icd.d/lvp_icd.aarch64.json",
                "LIBGL_ALWAYS_SOFTWARE" to "1"
            )
        }

        return GpuSelection(tier, env, reason)
    }
}
