package com.agentenv.app.env

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.system.Os
import com.agentenv.app.config.AppSettings
import com.agentenv.app.runtime.ShellRunner
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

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

    @Volatile
    private var running = false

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
        if (running) return
        running = true
        SetupService.start(context)
        executor.execute {
            try {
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
                    updateState(SetupPhase.INSTALLING_TOOLS, "Installing Node, Claude Code 2.1.112, and agy...")
                    val ok = runSetupScript(config)
                    LinkerShimGenerator.ensureShims(paths, force = true)
                    if (ok) {
                        paths.setupDoneMarker.writeText("ok\n")
                        updateState(SetupPhase.READY, "Environment ready (Claude Code 2.1.112 + agy)")
                    } else {
                        updateState(
                            SetupPhase.FAILED,
                            "Tool setup incomplete (open Terminal or Settings to retry).",
                        )
                    }
                } else {
                    updateState(SetupPhase.READY, "Environment ready")
                }
            } catch (t: Throwable) {
                appendLog("ERROR: ${t.message ?: t.javaClass.simpleName}")
                updateState(SetupPhase.FAILED, "Setup error: ${t.message ?: "unknown error"}")
            } finally {
                running = false
                SetupService.stop(context)
            }
        }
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
        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                appendLog(line)
                if (line.startsWith("STEP ")) {
                    updateState(SetupPhase.INSTALLING_TOOLS, line)
                } else if (line.contains("AGENTENV_SETUP_OK")) {
                    sawOk = true
                }
            }
        }
        val code = process.waitFor()
        return code == 0 && sawOk
    }

    private fun appendLog(line: String) {
        runCatching {
            paths.logDir.mkdirs()
            // Cap the setup log: apt/npm output over months of retries
            // must not grow without bound. Keep the newest ~128 KB.
            val log = paths.setupLogFile
            if (log.isFile && log.length() > 512 * 1024) {
                val tail = log.readBytes().let { it.copyOfRange((it.size - 128 * 1024).coerceAtLeast(0), it.size) }
                log.writeBytes(tail)
            }
            log.appendText(line + "\n")
        }
        val updated = (currentState.logTail + line).takeLast(40)
        currentState = currentState.copy(logTail = updated)
    }

    private fun updateState(phase: SetupPhase, message: String) {
        val next = currentState.copy(phase = phase, message = message)
        currentState = next
        mainHandler.post {
            for (l in listeners) {
                l(next)
            }
        }
    }
}
