package io.yonuxos.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuCapabilityProberTest {

    private val glibc = "/data/data/io.yonuxos/files/usr/glibc"
    private val tmp = "/data/data/io.yonuxos/files/usr/tmp"

    @Test
    fun selectsTier1TurnipForAdrenoWithKgsl() {
        val probe = GpuCapabilityProber.GpuProbeResult(
            available = true, hasKgsl = true, hasDmaHeap = true,
            vendorId = GpuCapabilityProber.VENDOR_QUALCOMM,
            apiMajor = 1, apiMinor = 3, deviceName = "Adreno (TM) 750"
        )
        val sel = GpuCapabilityProber.selectTier(probe, glibc, tmp)
        assertEquals(GpuCapabilityProber.GpuTier.TIER1_TURNIP_KGSL, sel.tier)
        assertEquals("zink", sel.env["GALLIUM_DRIVER"])
        assertTrue(sel.env["VK_ICD_FILENAMES"]!!.contains("freedreno_icd"))
    }

    @Test
    fun selectsTier2AVulkanProxyForModernMaliOrXclipse() {
        val probe = GpuCapabilityProber.GpuProbeResult(
            available = true, hasKgsl = false, hasDmaHeap = true,
            vendorId = GpuCapabilityProber.VENDOR_SAMSUNG,
            apiMajor = 1, apiMinor = 3, deviceName = "Samsung Xclipse 940"
        )
        val sel = GpuCapabilityProber.selectTier(probe, glibc, tmp)
        assertEquals(GpuCapabilityProber.GpuTier.TIER2A_VULKAN_PROXY, sel.tier)
        assertEquals("$tmp/vkproxy.sock", sel.env["VKPROXY_SOCKET"])
    }

    @Test
    fun selectsTier2BVirglForOlderMaliVulkan10() {
        val probe = GpuCapabilityProber.GpuProbeResult(
            available = true, hasKgsl = false, hasDmaHeap = false,
            vendorId = GpuCapabilityProber.VENDOR_ARM_MALI,
            apiMajor = 1, apiMinor = 1, deviceName = "Mali-G52"
        )
        val sel = GpuCapabilityProber.selectTier(probe, glibc, tmp)
        assertEquals(GpuCapabilityProber.GpuTier.TIER2B_VIRGL, sel.tier)
        assertEquals("virpipe", sel.env["GALLIUM_DRIVER"])
    }

    @Test
    fun selectsTier3SoftwareWhenNoGpu() {
        val probe = GpuCapabilityProber.GpuProbeResult(
            available = false, hasKgsl = false, hasDmaHeap = false,
            vendorId = 0u, apiMajor = 0, apiMinor = 0, deviceName = "none"
        )
        val sel = GpuCapabilityProber.selectTier(probe, glibc, tmp)
        assertEquals(GpuCapabilityProber.GpuTier.TIER3_SOFTWARE, sel.tier)
        assertEquals("1", sel.env["LIBGL_ALWAYS_SOFTWARE"])
    }
}
