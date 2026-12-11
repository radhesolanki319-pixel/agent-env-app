package com.agentenv.app.env

import android.content.Context
import android.os.Handler
import android.os.StatFs
import android.os.Looper
import android.system.Os
import com.agentenv.app.config.AppSettings
import com.agentenv.app.runtime.ProcessTree
import com.agentenv.app.runtime.ShellRunner
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class SetupPhase {
    IDLE,
    EXTRACTING,
    INSTALLING_TOOLS,
    READY,
    FAILED,
}

data class SetupState(
    val phase: SetupPhase = SetupPhase.IDLE,
    val message: String = "Checking environment...",
    val logTail: List<String> = emptyList(),
)

class SetupManager(
    private val context: Context,
    private val settings: AppSettings,
    val paths: EnvPaths,
) {
    private val installer = BootstrapInstaller(context, paths)
    private val runner = ShellRunner(paths)
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(SetupState) -> Unit>()

    @Volatile
    var currentState: SetupState = SetupState()
        private set

    // appendLog (setup thread) and updateState (setup + installer
    // callbacks) both copy-modify currentState; without a lock one
    // can overwrite the other's phase/logTail update.
    private val stateLock = Any()

    // CAS-guarded: two near-simultaneous ensureReadyAsync calls (launch
    // + Retry tap) must never run two setups over the same prefix.
    private val running = AtomicBoolean(false)

    // Set when the user taps Retry while an automatic retry wait is in
    // progress, so the wait ends immediately instead of doing nothing.
    @Volatile
    private var wakeRetry = false

    fun addListener(listener: (SetupState) -> Unit) {
        listeners.add(listener)
        listener(currentState)
    }

    fun removeListener(listener: (SetupState) -> Unit) {
        listeners.remove(listener)
    }

    fun isFullyReady(): Boolean =
        installer.isBootstrapped() && paths.setupDoneMarker.isFile

    fun ensureReadyAsync(forceToolSetup: Boolean = false) {
        if (!running.compareAndSet(false, true)) {
            // A manual Retry tap during the automatic-retry wait should
            // skip the wait, not be silently ignored.
            wakeRetry = true
            return
        }
        wakeRetry = false
        SetupService.start(context)
        executor.execute {
            try {
                // Low-storage preflight: bootstrap + Python + Hermes
                // need roughly 700 MB. Failing halfway with a cryptic apt
                // error (and auto-retrying it 3x) helps nobody — say the
                // real reason once, clearly, before starting. Skipped
                // when setup already finished (nothing big left to write).
                if (!isFullyReady()) {
                    val freeMb = runCatching {
                        StatFs(paths.filesDir.absolutePath).availableBytes / (1024 * 1024)
                    }.getOrDefault(Long.MAX_VALUE)
                    if (freeMb < 700) {
                        appendLog("Setup blocked: only ${freeMb}MB free, need ~700MB")
                        updateState(
                            SetupPhase.FAILED,
                            "Phone me jagah kam hai (${freeMb} MB khaali, setup ko ~700 MB chahiye). Kuch jagah khaali karke Retry dabao.",
                        )
                        return@execute
                    }
                }
                // Setup must be automatic (user does zero manual steps):
                // a network hiccup mid-install retries by itself with
                // backoff instead of parking on FAILED until the user
                // notices and taps Retry. The script is idempotent, so
                // re-running it only redoes the missing pieces.
                val waitsSec = listOf(45, 90, 180)
                var attempt = 0
                while (true) {
                    attempt++
                    val failure = runSetupOnce(forceToolSetup)
                    if (failure == null) break
                    if (attempt > waitsSec.size) {
                        updateState(SetupPhase.FAILED, failure)
                        break
                    }
                    val waitSec = waitsSec[attempt - 1]
                    appendLog("Setup attempt $attempt failed; auto-retry in ${waitSec}s")
                    updateState(
                        SetupPhase.INSTALLING_TOOLS,
                        "Setup atka (network?) — ${waitSec}s me khud dobara koshish karega. Retry dabane se turant hoga.",
                    )
                    waitOrWake(waitSec)
                }
            } finally {
                running.set(false)
                SetupService.stop(context)
            }
        }
    }

    // Returns null on success, or the user-facing failure message.
    private fun runSetupOnce(forceToolSetup: Boolean): String? {
        return try {
            val config = settings.load()
            if (!installer.isBootstrapped()) {
                updateState(SetupPhase.EXTRACTING, "Setting up Linux environment...")
                installer.installIfNeeded(config) { msg ->
                    updateState(SetupPhase.EXTRACTING, msg)
                }
            } else {
                paths.ensureBaseDirs()
                paths.syncProviderFiles(config)
                LinkerShimGenerator.ensureShims(paths)
            }

            if (forceToolSetup || !paths.setupDoneMarker.isFile) {
                updateState(SetupPhase.INSTALLING_TOOLS, "Installing Python and Hermes Agent...")
                val ok = runSetupScript(config)
                LinkerShimGenerator.ensureShims(paths, force = true)
                if (ok) {
                    paths.setupDoneMarker.writeText("ok\n")
                    updateState(SetupPhase.READY, "Environment ready (Hermes Agent)")
                    null
                } else {
                    "Tool setup incomplete (open Terminal or Settings to retry)."
                }
            } else {
                updateState(SetupPhase.READY, "Environment ready")
                null
            }
        } catch (t: Throwable) {
            appendLog("ERROR: ${t.message ?: t.javaClass.simpleName}")
            "Setup error: ${t.message ?: "unknown error"}"
        }
    }

    private fun waitOrWake(seconds: Int) {
        var waitedMs = 0L
        val totalMs = seconds * 1000L
        while (waitedMs < totalMs && !wakeRetry) {
            Thread.sleep(500)
            waitedMs += 500
        }
        wakeRetry = false
    }

    fun syncProviderNow() {
        val config = settings.load()
        paths.syncProviderFiles(config)
        LinkerShimGenerator.ensureShims(paths)
    }

    private fun runSetupScript(config: com.agentenv.app.config.UserConfig): Boolean {
        val scriptFile = File(paths.agentEnvDir, "setup-env.sh")
        val content = context.assets.open("scripts/setup-env.sh").bufferedReader().use { it.readText() }
        scriptFile.writeText(content)
        runCatching { Os.chmod(scriptFile.absolutePath, 0x1ED) }

        val spec = runner.buildBashCommandSpec(
            command = "bash '${scriptFile.absolutePath}'",
            config = config,
            cwd = paths.homeDir,
        )
        val process = runner.startProcess(spec)
        var sawOk = false
        // Inactivity watchdog: apt/npm/curl normally print steadily.
        // 15 min of total silence means a wedged network call — without
        // this, setup hung forever, auto-retry never fired, and Retry
        // taps did nothing (wakeRetry only ends the retry wait).
        val lastLineAt = AtomicLong(System.currentTimeMillis())
        val watchdogDone = AtomicBoolean(false)
        Thread {
            while (!watchdogDone.get() && process.isAlive) {
                Thread.sleep(15_000)
                if (!watchdogDone.get() && process.isAlive &&
                    System.currentTimeMillis() - lastLineAt.get() > 15 * 60 * 1000L
                ) {
                    appendLog("Setup watchdog: 15 min silence, killing stuck setup")
                    ProcessTree.killTree(process)
                    break
                }
            }
        }.apply { isDaemon = true }.start()
        try {
        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                lastLineAt.set(System.currentTimeMillis())
                appendLog(line)
                if (line.startsWith("STEP ")) {
                    updateState(SetupPhase.INSTALLING_TOOLS, line)
                } else if (line.contains("AGENTENV_SETUP_OK")) {
                    sawOk = true
                }
            }
        }
        } finally {
            watchdogDone.set(true)
        }
        // Stdout EOF does not prove the process exited: a wedged child
        // that closed its output would hang setup (and auto-retry)
        // forever here. Give it a grace period, then kill the tree.
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            appendLog("Setup watchdog: output band, process atka — killing")
            ProcessTree.killTree(process)
            process.waitFor(10, TimeUnit.SECONDS)
            return false
        }
        return process.exitValue() == 0 && sawOk
    }

    private fun appendLog(line: String) {
        runCatching {
            paths.logDir.mkdirs()
            // Cap the setup log: apt/npm output over months of retries
            // must not grow without bound. Keep the newest ~128 KB.
            val log = paths.setupLogFile
            if (log.isFile && log.length() > 512 * 1024) {
                // Read only the tail: readBytes() on a log that somehow
                // grew huge would spike memory on every setup line.
                val keep = 128 * 1024
                val tail = ByteArray(keep)
                RandomAccessFile(log, "r").use { raf ->
                    raf.seek(log.length() - keep)
                    raf.readFully(tail)
                }
                log.writeBytes(tail)
            }
            log.appendText(line + "\n")
        }
        synchronized(stateLock) {
            val updated = (currentState.logTail + line).takeLast(40)
            currentState = currentState.copy(logTail = updated)
        }
    }

    private fun updateState(phase: SetupPhase, message: String) {
        val next = synchronized(stateLock) {
            currentState.copy(phase = phase, message = message)
                .also { currentState = it }
        }
        mainHandler.post {
            for (l in listeners) {
                l(next)
            }
        }
    }
}
