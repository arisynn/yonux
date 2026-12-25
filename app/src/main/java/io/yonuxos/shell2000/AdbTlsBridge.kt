package io.yonuxos.shell2000

/**
 * JNI bridge to Rust `adb-tls` crate (SPAKE2+ pairing + ADB binary packet framing).
 */
object AdbTlsBridge {
    init {
        System.loadLibrary("packmgr_jni")
    }

    external fun nativeCreateAdbOpenShellPacket(localId: Int, command: String): ByteArray?
    external fun nativeSpake2Init(pairingCode: String): String
}
