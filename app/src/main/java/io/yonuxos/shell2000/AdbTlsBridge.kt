package io.yonuxos.shell2000

import android.content.Context
import java.io.File

/**
 * JNI bridge to Rust `adb-tls` crate (TLS 1.3 + SPAKE2+ pairing + ADB shell execution).
 */
object AdbTlsBridge {
    init {
        System.loadLibrary("packmgr_jni")
    }

    external fun nativeCreateAdbOpenShellPacket(localId: Int, command: String): ByteArray?
    external fun nativeSpake2Init(pairingCode: String): String

    external fun nativePairWirelessAdb(
        host: String,
        port: Int,
        pairingCode: String,
        certPath: String,
        keyPath: String
    ): String

    external fun nativeExecAdbShell(
        host: String,
        port: Int,
        certPath: String,
        keyPath: String,
        command: String
    ): String

    fun certFile(context: Context): File = File(context.noBackupFilesDir, "adb_tls/client_cert.der")
    fun keyFile(context: Context): File = File(context.noBackupFilesDir, "adb_tls/client_key.der")

    fun buildDaemonLaunchCommand(apkPath: String, expectedAppUid: Int): String {
        return "CLASSPATH='$apkPath' setsid /system/bin/app_process / io.yonuxos.shell2000.TermShellBinderServer $expectedAppUid >/dev/null 2>&1 </dev/null &"
    }
}
