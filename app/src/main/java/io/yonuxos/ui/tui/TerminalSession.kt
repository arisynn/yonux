package io.yonuxos.ui.tui

import android.os.ParcelFileDescriptor
import io.yonuxos.service.PtyNative
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class TerminalSession(
    var title: String,
    private val shellPath: String,
    private val cwd: String,
    private val args: Array<String>,
    private val env: Array<String>,
    onOsc52Clipboard: (String) -> Unit
) {
    val emulator = TerminalEmulator(
        rows = 24,
        cols = 80,
        onTitleChanged = { newTitle ->
            title = newTitle
            onRedraw?.invoke()
        },
        onOsc52Clipboard = onOsc52Clipboard
    )

    var onRedraw: (() -> Unit)? = null
    var onExit: ((Int) -> Unit)? = null

    private var pfd: ParcelFileDescriptor? = null
    private var outputStream: FileOutputStream? = null
    private var childPid: Int = -1
    private val alive = AtomicBoolean(false)

    fun start(rows: Int = 24, cols: Int = 80) {
        if (alive.getAndSet(true)) return
        emulator.buffer.resize(rows, cols)
        val result = PtyNative.createSubprocess(shellPath, cwd, args, env, rows, cols)
        if (result == null || result.size < 2) {
            alive.set(false)
            emulator.feed("\r\n[Yonux] Failed to spawn PTY subprocess.\r\n")
            onRedraw?.invoke()
            return
        }

        val masterFd = result[0]
        childPid = result[1]
        val descriptor = ParcelFileDescriptor.adoptFd(masterFd)
        pfd = descriptor
        val input = FileInputStream(descriptor.fileDescriptor)
        outputStream = FileOutputStream(descriptor.fileDescriptor)

        Thread({
            val buf = ByteArray(8192)
            try {
                while (alive.get()) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    synchronized(emulator) {
                        emulator.feedBytes(buf, n)
                    }
                    onRedraw?.invoke()
                }
            } catch (_: Throwable) {
                // Stream closed on exit
            } finally {
                val exitCode = if (childPid > 0) PtyNative.waitFor(childPid) else 0
                alive.set(false)
                onExit?.invoke(exitCode)
            }
        }, "yonux-pty-reader").start()
    }

    fun write(bytes: ByteArray) {
        val out = outputStream ?: return
        Thread {
            runCatching {
                out.write(bytes)
                out.flush()
            }
        }.start()
    }

    fun writeText(text: String) {
        write(text.toByteArray(Charsets.UTF_8))
    }

    fun resize(rows: Int, cols: Int) {
        synchronized(emulator) {
            emulator.buffer.resize(rows, cols)
        }
        val fd = pfd?.fd ?: -1
        if (fd >= 0) {
            PtyNative.setPtyWindowSize(fd, rows, cols)
        }
        onRedraw?.invoke()
    }

    fun destroy() {
        alive.set(false)
        if (childPid > 0) {
            PtyNative.sendSignal(childPid, 15) // SIGTERM
            childPid = -1
        }
        runCatching { outputStream?.close() }
        outputStream = null
        runCatching { pfd?.close() }
        pfd = null
    }
}
