package io.yonuxos.service

import android.os.ParcelFileDescriptor
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Listens on `$PREFIX/tmp/control.sock` (real POSIX listening `AF_UNIX` `SOCK_STREAM` socket
 * created via `socket() + bind() + chmod(0600) + listen(16)` in `libyonux_pty.so`) for JSON
 * commands emitted by the Rust `yonuxctl` / `termctl` multicall binary (`x11-start`, `x11-stop`,
 * `as-shell`, `gpu-driver`, `fix-phantom-killer`).
 */
class ControlSocketServer(
    private val socketFile: File,
    private val handler: (JSONObject) -> JSONObject
) {
    private val running = AtomicBoolean(false)
    private val listenFd = AtomicInteger(-1)
    private val executor = Executors.newCachedThreadPool()

    fun start() {
        if (running.getAndSet(true)) return
        executor.execute {
            try {
                socketFile.parentFile?.mkdirs()
                val fd = PtyNative.bindAndListenUnixSocket(socketFile.absolutePath, 16)
                if (fd < 0) {
                    Log.e(TAG, "Failed binding/listening on ${socketFile.absolutePath} (err=${-fd})")
                    running.set(false)
                    return@execute
                }
                listenFd.set(fd)
                Log.i(TAG, "Listening on ${socketFile.absolutePath} (fd=$fd)")

                while (running.get()) {
                    val clientFd = PtyNative.acceptUnixSocket(fd)
                    if (clientFd < 0) {
                        if (!running.get()) break
                        val err = -clientFd
                        Log.w(TAG, "accept() returned errno=$err on ${socketFile.absolutePath}")
                        if (err == 9 /* EBADF */ || err == 22 /* EINVAL */) break
                        continue
                    }
                    executor.execute { handleClientFd(clientFd) }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "ControlSocketServer loop terminated: ${t.message}", t)
                running.set(false)
            }
        }
    }

    private fun handleClientFd(clientFd: Int) {
        val pfd = ParcelFileDescriptor.adoptFd(clientFd)
        pfd.use { descriptor ->
            val fd = descriptor.fileDescriptor
            try {
                val reader = BufferedReader(InputStreamReader(FileInputStream(fd), StandardCharsets.UTF_8))
                val line = reader.readLine() ?: return
                val req = JSONObject(line)
                val resp = handler(req)
                val writer = OutputStreamWriter(FileOutputStream(fd), StandardCharsets.UTF_8)
                writer.write(resp.toString())
                writer.write("\n")
                writer.flush()
            } catch (t: Throwable) {
                Log.w(TAG, "Control request handling error: ${t.message}", t)
                runCatching {
                    val err = JSONObject().apply {
                        put("ok", false)
                        put("message", t.message ?: "control error")
                        put("exit_code", 1)
                    }
                    val writer = OutputStreamWriter(FileOutputStream(fd), StandardCharsets.UTF_8)
                    writer.write(err.toString())
                    writer.write("\n")
                    writer.flush()
                }
            }
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        val fd = listenFd.getAndSet(-1)
        if (fd >= 0) {
            runCatching { PtyNative.shutdownAndCloseFd(fd) }
        }
        runCatching { socketFile.delete() }
        executor.shutdownNow()
    }

    companion object {
        private const val TAG = "YonuxControlSock"
    }
}
