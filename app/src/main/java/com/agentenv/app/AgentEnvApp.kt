package com.agentenv.app

import android.app.Application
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

    override fun onCreate() {
        super.onCreate()
        settings = AppSettings(this)
        paths = EnvPaths(this)
        setupManager = SetupManager(this, settings, paths)
        chatStore = ChatStore(paths)
    }
}
