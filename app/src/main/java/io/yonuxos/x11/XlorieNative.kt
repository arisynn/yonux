package io.yonuxos.x11

import android.view.Surface

/** Loaded strictly inside the isolated `:x11` process. */
object XlorieNative {
    init {
        System.loadLibrary("yonux_xlorie")
    }

    external fun nativeStartServer(
        socketDir: String,
        displayNum: Int,
        width: Int,
        height: Int,
        dpi: Int
    ): Boolean

    external fun nativeAttachSurface(surface: Surface?, width: Int, height: Int)
    external fun nativeDetachSurface()
    external fun nativeWaitFenceFd(fenceFd: Int, timeoutMs: Int): Boolean
    external fun nativeGetRenderTid(): Int
    external fun nativeShutdown()
}
