package io.yonuxos.x11

/** Loaded strictly inside the isolated `:x11` process. Backed by real `bylaws/libadrenotools`. */
object VkProxyNative {
    init {
        System.loadLibrary("yonux_vkproxy")
    }

    external fun nativeProbeHostVulkan(): String

    external fun nativeLoadCustomAdrenoDriver(
        tmpLibDir: String?,
        hookLibDir: String,
        customDriverDir: String,
        customDriverName: String
    ): Boolean

    external fun nativeSetAdrenoTurbo(turbo: Boolean)
}
