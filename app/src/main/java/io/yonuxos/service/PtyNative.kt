package io.yonuxos.service

object PtyNative {
    init {
        System.loadLibrary("yonux_pty")
    }

    external fun createSubprocess(
        cmd: String,
        cwd: String?,
        args: Array<String>,
        env: Array<String>,
        rows: Int,
        cols: Int
    ): IntArray?

    external fun setPtyWindowSize(fd: Int, rows: Int, cols: Int)
    external fun waitFor(pid: Int): Int
    external fun sendSignal(pid: Int, sig: Int)
    external fun closeFd(fd: Int)

    external fun bindAndListenUnixSocket(path: String, backlog: Int): Int
    external fun acceptUnixSocket(listenFd: Int): Int
    external fun shutdownAndCloseFd(fd: Int)
}
