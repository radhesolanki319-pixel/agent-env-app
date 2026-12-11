package com.agentenv.app.env

import android.content.Context
import android.os.Build
import android.system.Os
import com.agentenv.app.config.UserConfig
import org.json.JSONObject
import java.io.File

class EnvPaths(context: Context) {
    private val appContext = context.applicationContext
    val filesDir: File = appContext.filesDir
    val packageName: String = appContext.packageName
    val prefixDir: File = File(filesDir, "usr")
    val stagingDir: File = File(filesDir, "usr.staging")
    val homeDir: File = File(filesDir, "home")
    val tmpDir: File = File(prefixDir, "tmp")
    val agentEnvDir: File = File(homeDir, ".agentenv")
    val logDir: File = File(agentEnvDir, "logs")
    val shimFile: File = File(prefixDir, "etc/agentenv-shims.sh")
    val bootstrapMarker: File = File(prefixDir, ".bootstrap-ready")
    val setupDoneMarker: File = File(agentEnvDir, ".setup-v2-hermes-done")
    val setupLogFile: File = File(logDir, "setup.log")
    val crashLogFile: File = File(logDir, "last-crash.txt")

    // On Android 10+ (API 29+) with targetSdk 29+, SELinux blocks direct execve()
    // of binaries in writable app-private directories. Invoking via /system/bin/linker64
    // bypasses the direct exec restriction on the outer binary.
    fun linkerPath(): String? = when {
        // targetSdk 28 (sideload-only): Android does not apply the W^X
        // app_data_file exec block, so prefix binaries exec directly --
        // the device-proven Termux/AntiGem route. Linker route stays as
        // fallback only if targetSdk is ever raised to 29+.
        appContext.applicationInfo.targetSdkVersion < Build.VERSION_CODES.Q -> null
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> null
        File("/system/bin/linker64").exists() -> "/system/bin/linker64"
        File("/apex/com.android.runtime/bin/linker64").exists() -> "/apex/com.android.runtime/bin/linker64"
        File("/system/bin/linker").exists() -> "/system/bin/linker"
        else -> null
    }

    fun ensureBaseDirs() {
        homeDir.mkdirs()
        tmpDir.mkdirs()
        agentEnvDir.mkdirs()
        logDir.mkdirs()
    }

    fun buildEnvMap(config: UserConfig): MutableMap<String, String> {
        ensureBaseDirs()
        val env = LinkedHashMap<String, String>()
        val prefix = prefixDir.absolutePath
        val home = homeDir.absolutePath
        val localBin = File(home, ".local/bin").absolutePath
        val prefixBin = File(prefix, "bin").absolutePath
        val prefixLib = File(prefix, "lib").absolutePath

        env["PREFIX"] = prefix
        env["HOME"] = home
        env["TMPDIR"] = tmpDir.absolutePath
        env["TEMP"] = tmpDir.absolutePath
        env["TMP"] = tmpDir.absolutePath
        env["SHELL"] = File(prefixBin, "bash").takeIf { it.exists() }?.absolutePath ?: "/system/bin/sh"
        env["PATH"] = "$localBin:$prefixBin:/system/bin:/system/xbin:/vendor/bin"
        env["LD_LIBRARY_PATH"] = prefixLib
        env["TERM"] = "xterm-256color"
        env["COLORTERM"] = "truecolor"
        env["LANG"] = "C.UTF-8"
        env["LC_ALL"] = "C.UTF-8"
        env["AGENTENV_PACKAGE"] = packageName
        env["HERMES_HOME"] = File(home, ".hermes").absolutePath
        env["TERMUX__PREFIX"] = prefix
        env["TERMUX_APP__DATA_DIR"] = appContext.applicationInfo.dataDir

        File(prefix, "share/terminfo").takeIf { it.isDirectory }?.let {
            env["TERMINFO"] = it.absolutePath
        }

        val certPem = File(prefix, "etc/tls/cert.pem")
        val fallbackSystemCerts = "/system/etc/security/cacerts"
        val tlsPath = if (certPem.isFile) certPem.absolutePath else fallbackSystemCerts
        env["SSL_CERT_FILE"] = tlsPath
        env["CURL_CA_BUNDLE"] = tlsPath
        env["REQUESTS_CA_BUNDLE"] = tlsPath
        if (certPem.isFile) {
            env["NODE_EXTRA_CA_CERTS"] = certPem.absolutePath
        }
        File(prefix, "etc/tls/openssl.cnf").takeIf { it.isFile }?.let {
            env["OPENSSL_CONF"] = it.absolutePath
        }

        File(prefix, "etc/apt/apt.conf").takeIf { it.isFile }?.let {
            env["APT_CONFIG"] = it.absolutePath
        }
        env["DPKG_ADMINDIR"] = File(prefix, "var/lib/dpkg").absolutePath
        env["GIT_EXEC_PATH"] = File(prefix, "libexec/git-core").absolutePath
        env["GIT_TEMPLATE_DIR"] = File(prefix, "share/git-core/templates").absolutePath
        env["GIT_CONFIG_NOSYSTEM"] = "1"
        if (shimFile.isFile) {
            env["BASH_ENV"] = shimFile.absolutePath
        }

        // Provider configuration from user settings (never hardcoded).
        val anthropicRoot = config.anthropicRootUrl()
        val openAiBase = config.openAiV1Url()
        val model = config.model.ifBlank { "qwen3-235b" }
        val key = config.apiKey

        if (anthropicRoot.isNotBlank()) {
            env["ANTHROPIC_BASE_URL"] = anthropicRoot
        }
        if (key.isNotBlank()) {
            env["ANTHROPIC_API_KEY"] = key
            env["OPENAI_API_KEY"] = key
            env["CUSTOM_API_KEY"] = key
            env["FREELLMAPI_KEY"] = key
        }
        env["ANTHROPIC_MODEL"] = model
        env["ANTHROPIC_SMALL_FAST_MODEL"] = model
        env["OPENAI_BASE_URL"] = openAiBase
        env["OPENAI_MODEL"] = model

        return env
    }

    // Writes provider.env and ~/.hermes/.env using current user config.
    fun syncProviderFiles(config: UserConfig) {
        ensureBaseDirs()
        val anthropicRoot = config.anthropicRootUrl()
        val openAiBase = config.openAiV1Url()
        val model = config.model.ifBlank { "qwen3-235b" }
        val key = config.apiKey

        val providerEnvFile = File(agentEnvDir, "provider.env")
        val envText = buildString {
            appendLine("# Generated by AgentEnv from Settings. User choices are preserved.")
            appendLine("export ANTHROPIC_BASE_URL=${shellQuote(anthropicRoot)}")
            appendLine("export ANTHROPIC_MODEL=${shellQuote(model)}")
            appendLine("export ANTHROPIC_SMALL_FAST_MODEL=${shellQuote(model)}")
            appendLine("export OPENAI_BASE_URL=${shellQuote(openAiBase)}")
            appendLine("export OPENAI_MODEL=${shellQuote(model)}")
            if (key.isNotBlank()) {
                appendLine("export ANTHROPIC_API_KEY=${shellQuote(key)}")
                appendLine("export OPENAI_API_KEY=${shellQuote(key)}")
                appendLine("export CUSTOM_API_KEY=${shellQuote(key)}")
                appendLine("export FREELLMAPI_KEY=${shellQuote(key)}")
            } else {
                appendLine("unset ANTHROPIC_API_KEY OPENAI_API_KEY CUSTOM_API_KEY FREELLMAPI_KEY 2>/dev/null || true")
            }
        }
        providerEnvFile.writeText(envText)
        runCatching { Os.chmod(providerEnvFile.absolutePath, 0x180) }

        // Hermes reads $HERMES_HOME/.env; mirror the provider values
        // there (user key from Settings only, never hardcoded).
        val hermesDir = File(homeDir, ".hermes").apply { mkdirs() }
        val hermesEnvFile = File(hermesDir, ".env")
        val hermesEnvText = buildString {
            appendLine("# Generated by AgentEnv from Settings.")
            appendLine("OPENAI_BASE_URL=$openAiBase")
            appendLine("OPENAI_MODEL=$model")
            appendLine("ANTHROPIC_BASE_URL=$anthropicRoot")
            appendLine("ANTHROPIC_MODEL=$model")
            if (key.isNotBlank()) {
                appendLine("OPENAI_API_KEY=$key")
                appendLine("ANTHROPIC_API_KEY=$key")
                appendLine("CUSTOM_API_KEY=$key")
                appendLine("FREELLMAPI_KEY=$key")
            }
        }
        hermesEnvFile.writeText(hermesEnvText)
        runCatching { Os.chmod(hermesEnvFile.absolutePath, 0x180) }
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"
}
