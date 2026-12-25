package io.yonuxos.service

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Listens on `$PREFIX/tmp/control.sock` (filesystem Unix Domain Socket) for JSON commands
 * emitted by the Rust `yonuxctl` / `termctl` multicall binary.
 */
class ControlSocketServer(
    private val socketFile: File,
    private val handler: (JSONObject) -> JSONObject
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: LocalServerSocket? = null
    private val executor = Executors.newCachedThreadPool()

    fun start() {
        if (running.getAndSet(true)) return
        executor.execute {
            try {
                socketFile.parentFile?.mkdirs()
                if (socketFile.exists()) socketFile.delete()
                val bindSocket = LocalSocket()
                bindSocket.bind(
                    LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM)
                )
                val server = LocalServerSocket(bindSocket.fileDescriptor)
                serverSocket = server

                while (running.get()) {
                    val client = try {
                        server.accept()
                    } catch (_: Throwable) {
                        if (!running.get()) break else continue
                    }
                    executor.execute { handleClient(client) }
                }
            } catch (_: Throwable) {
                running.set(false)
            }
        }
    }

    private fun handleClient(client: LocalSocket) {
        client.use { sock ->
            try {
                val reader = BufferedReader(InputStreamReader(sock.inputStream))
                val line = reader.readLine() ?: return
                val req = JSONObject(line)
                val resp = handler(req)
                val writer = OutputStreamWriter(sock.outputStream)
                writer.write(resp.toString())
                writer.write("\n")
                writer.flush()
            } catch (t: Throwable) {
                runCatching {
                    val err = JSONObject().apply {
                        put("ok", false)
                        put("message", t.message ?: "control error")
                        put("exit_code", 1)
                    }
                    val writer = OutputStreamWriter(sock.outputStream)
                    writer.write(err.toString())
                    writer.write("\n")
                    writer.flush()
                }
            }
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { socketFile.delete() }
        executor.shutdownNow()
    }
}
