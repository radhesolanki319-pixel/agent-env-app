package com.agentenv.app

import android.app.Application
import com.agentenv.app.chat.ChatAgentBridge
import com.agentenv.app.chat.ChatStore
import com.agentenv.app.config.AppSettings
import com.agentenv.app.env.EnvPaths
import com.agentenv.app.env.SetupManager

class AgentEnvApp : Application() {
    lateinit var settings: AppSettings
        private set
    lateinit var paths: EnvPaths
        private set
    lateinit var setupManager: SetupManager
        private set
    lateinit var chatStore: ChatStore
        private set

    // One bridge for the whole process: a turn must survive activity
    // recreation (rotation, theme change). When each MainActivity
    // made its own bridge, the recreated screen saw isRunning()==false
    // under a live turn — Stop looked like Send and could start an
    // overlapping turn while the first CLI kept running unseen.
    lateinit var bridge: ChatAgentBridge
        private set

    override fun onCreate() {
        super.onCreate()
        settings = AppSettings(this)
        paths = EnvPaths(this)
        installCrashRecorder()
        setupManager = SetupManager(this, settings, paths)
        chatStore = ChatStore(paths)
        bridge = ChatAgentBridge(paths)
    }

    // Record the full cause chain of any crash to logs/last-crash.txt
    // (Terminal > Crash Log) before the process dies, so a phone crash
    // leaves evidence instead of a silent disappearance.
    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                paths.ensureBaseDirs()
                val text = buildString {
                    appendLine("time=" + java.util.Date().toString())
                    appendLine("thread=" + thread.name)
                    var cause: Throwable? = error
                    var depth = 0
                    while (cause != null && depth < 8) {
                        appendLine("cause[$depth]=" + cause.javaClass.name + ": " + cause.message)
                        cause.stackTrace.take(25).forEach { appendLine("  at $it") }
                        cause = cause.cause
                        depth++
                    }
                }
                paths.crashLogFile.writeText(text)
            }
            if (previous != null) previous.uncaughtException(thread, error)
            else android.os.Process.killProcess(android.os.Process.myPid())
        }
    }
}
