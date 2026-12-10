package com.agentenv.app.runtime

import com.agentenv.app.config.UserConfig
import com.agentenv.app.env.EnvPaths
import com.agentenv.app.env.LinkerShimGenerator
import java.io.File

data class LaunchSpec(
    val executable: String,
    val argv: List<String>,
    val env: Map<String, String>,
    val cwd: File,
)

class ShellRunner(private val paths: EnvPaths) {

    fun buildBashCommandSpec(
        command: String,
        config: UserConfig,
        cwd: File = paths.homeDir,
    ): LaunchSpec {
        val env = paths.buildEnvMap(config)
        val bash = File(paths.prefixDir, "bin/bash")
        if (bash.exists()) {
            LinkerShimGenerator.ensureShims(paths)
            val prelude = buildString {
                if (paths.shimFile.isFile) {
                    append(". ").append(q(paths.shimFile.absolutePath)).append(" 2>/dev/null; ")
                }
                val providerEnv = File(paths.agentEnvDir, "provider.env")
                if (providerEnv.isFile) {
                    append(". ").append(q(providerEnv.absolutePath)).append(" 2>/dev/null; ")
                }
            }
            val fullScript = prelude + command
            val linker = paths.linkerPath()
            return if (linker != null) {
                LaunchSpec(
                    executable = linker,
                    argv = listOf(linker, bash.absolutePath, "-c", fullScript),
                    env = env,
                    cwd = cwd,
                )
            } else {
                LaunchSpec(
                    executable = bash.absolutePath,
                    argv = listOf(bash.absolutePath, "-c", fullScript),
                    env = env,
                    cwd = cwd,
                )
            }
        }
        return LaunchSpec(
            executable = "/system/bin/sh",
            argv = listOf("/system/bin/sh", "-c", command),
            env = env,
            cwd = cwd,
        )
    }

    fun buildInteractiveShellSpec(
        config: UserConfig,
        cwd: File = paths.homeDir,
    ): LaunchSpec {
        val env = paths.buildEnvMap(config)
        val bash = File(paths.prefixDir, "bin/bash")
        if (bash.exists()) {
            LinkerShimGenerator.ensureShims(paths)
            val rcFile = File(paths.homeDir, ".bashrc")
            val args = if (rcFile.isFile) {
                listOf(bash.absolutePath, "--rcfile", rcFile.absolutePath, "-i")
            } else {
                listOf(bash.absolutePath, "-i")
            }
            val linker = paths.linkerPath()
            return if (linker != null) {
                LaunchSpec(
                    executable = linker,
                    argv = listOf(linker) + args,
                    env = env,
                    cwd = cwd,
                )
            } else {
                LaunchSpec(
                    executable = bash.absolutePath,
                    argv = args,
                    env = env,
                    cwd = cwd,
                )
            }
        }
        return LaunchSpec(
            executable = "/system/bin/sh",
            argv = listOf("sh", "-i"),
            env = env,
            cwd = cwd,
        )
    }

    fun startProcess(spec: LaunchSpec): Process {
        val builder = ProcessBuilder(spec.argv)
        builder.directory(spec.cwd)
        builder.redirectErrorStream(true)
        val env = builder.environment()
        env.clear()
        env.putAll(spec.env)
        return builder.start()
    }

    private fun q(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
