package io.yonuxos.x11

/** Loaded strictly inside `:x11` to hint same-process render/proxy TIDs without EINVAL. */
object AdpfNative {
    init {
        System.loadLibrary("yonux_adpf")
    }

    external fun nativeStartSession(renderTid: Int, targetDurationNs: Long): Boolean
    external fun nativeReportWorkDuration(durationNs: Long)
    external fun nativeCloseSession()
}
