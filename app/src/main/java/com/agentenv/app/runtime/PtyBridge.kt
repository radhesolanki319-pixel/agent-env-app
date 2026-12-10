package com.agentenv.app.runtime

import android.os.ParcelFileDescriptor
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

class PtySession private constructor(
    val pid: Int,
    private val descriptor: ParcelFileDescriptor,
) {
    val input = FileInputStream(descriptor.fileDescriptor)
    private val output = FileOutputStream(descriptor.fileDescriptor)
    private val writeLock = Any()

    @Volatile
    var closed: Boolean = false
        private set

    fun write(bytes: ByteArray) {
        if (closed || bytes.isEmpty()) return
        synchronized(writeLock) {
            try {
                output.write(bytes)
                output.flush()
            } catch (_: IOException) {
            }
        }
    }

    fun writeText(text: String) {
        write(text.toByteArray(Charsets.UTF_8))
    }

    fun resize(rows: Int, cols: Int) {
        if (!closed) {
            PtyBridge.resize(descriptor.fd, rows, cols)
        }
    }

    fun waitFor(): Int = PtyBridge.waitFor(pid)

    fun sendInterrupt() {
        write(byteArrayOf(3))
    }

    fun kill(signal: Int = OsConstants.SIGTERM) {
        PtyBridge.kill(pid, signal)
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { descriptor.close() }
    }

    companion object {
        fun start(
            executable: String,
            argv: List<String>,
            env: Map<String, String>,
            cwd: File,
            rows: Int = 36,
            cols: Int = 90,
        ): PtySession {
            check(PtyBridge.available) { "libagentpty.so is not loaded" }
            val pidArr = IntArray(1)
            val envp = env.entries.map { "${it.key}=${it.value}" }.toTypedArray()
            val fd = PtyBridge.nativeStart(
                executable,
                argv.toTypedArray(),
                envp,
                cwd.absolutePath,
                rows.coerceAtLeast(10),
                cols.coerceAtLeast(20),
                pidArr,
            )
            return PtySession(pidArr[0], ParcelFileDescriptor.adoptFd(fd))
        }
    }
}

object PtyBridge {
    val available: Boolean by lazy {
        runCatching { System.loadLibrary("agentpty") }.isSuccess
    }

    fun resize(fd: Int, rows: Int, cols: Int) {
        if (available) {
            nativeResize(fd, rows.coerceAtLeast(10), cols.coerceAtLeast(20))
        }
    }

    fun waitFor(pid: Int): Int = if (available) nativeWaitFor(pid) else -1

    fun kill(pid: Int, signal: Int): Int = if (available) nativeKill(pid, signal) else -1

    @JvmStatic
    external fun nativeStart(
        path: String,
        argv: Array<String>,
        envp: Array<String>,
        cwd: String,
        rows: Int,
        cols: Int,
        pid: IntArray,
    ): Int

    @JvmStatic
    private external fun nativeResize(fd: Int, rows: Int, cols: Int)

    @JvmStatic
    private external fun nativeWaitFor(pid: Int): Int

    @JvmStatic
    private external fun nativeKill(pid: Int, signal: Int): Int
}
