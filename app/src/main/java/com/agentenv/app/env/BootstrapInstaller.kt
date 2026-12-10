package com.agentenv.app.env

import android.content.Context
import android.system.Os
import com.agentenv.app.config.UserConfig
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

class BootstrapInstaller(
    private val context: Context,
    private val paths: EnvPaths,
) {
    fun isBootstrapped(): Boolean =
        paths.bootstrapMarker.isFile &&
            File(paths.prefixDir, "bin/bash").exists()

    fun installIfNeeded(config: UserConfig, onProgress: (String) -> Unit) {
        if (isBootstrapped()) {
            paths.ensureBaseDirs()
            paths.syncProviderFiles(config)
            LinkerShimGenerator.ensureShims(paths)
            return
        }

        onProgress("Preparing Linux environment...")
        paths.ensureBaseDirs()

        if (paths.stagingDir.exists()) {
            paths.stagingDir.deleteRecursively()
        }
        paths.stagingDir.mkdirs()

        val symlinks = ArrayList<Pair<String, String>>()
        val assetStream = openBootstrapStream(onProgress)
        assetStream.use { raw ->
            ZipInputStream(BufferedInputStream(raw, 64 * 1024)).use { zip ->
                val buffer = ByteArray(64 * 1024)
                var count = 0
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val rel = entry.name.removePrefix("./").removePrefix("/")
                    if (rel.isEmpty()) {
                        zip.closeEntry()
                        continue
                    }
                    if (rel.split('/').any { it == ".." }) {
                        throw IllegalStateException("Unsafe zip entry: $rel")
                    }

                    if (rel == "SYMLINKS.txt") {
                        val content = zip.readBytes().toString(Charsets.UTF_8)
                        for (line in content.lineSequence()) {
                            val trimmed = line.trim()
                            if (trimmed.isEmpty()) continue
                            val sep = trimmed.indexOf('←')
                            if (sep > 0) {
                                val target = trimmed.substring(0, sep)
                                val linkPath = trimmed.substring(sep + 1)
                                    .removePrefix("./")
                                    .removePrefix("/")
                                symlinks.add(target to linkPath)
                            }
                        }
                        zip.closeEntry()
                        continue
                    }

                    val outFile = File(paths.stagingDir, rel)
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            while (true) {
                                val n = zip.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                            }
                        }
                        val isTextCandidate = rewriteTextPathsIfNeeded(outFile, rel)
                        if (shouldBeExecutable(rel, outFile, isTextCandidate)) {
                            runCatching { Os.chmod(outFile.absolutePath, 0x1ED) }
                        } else {
                            runCatching { Os.chmod(outFile.absolutePath, 0x1A4) }
                        }
                    }

                    count++
                    if (count % 400 == 0) {
                        onProgress("Extracting Linux prefix ($count files)...")
                    }
                    zip.closeEntry()
                }
            }
        }

        onProgress("Linking Termux symlinks (${symlinks.size})...")
        for ((rawTarget, relLinkPath) in symlinks) {
            if (relLinkPath.split('/').any { it == ".." }) continue
            val linkFile = File(paths.stagingDir, relLinkPath)
            linkFile.parentFile?.mkdirs()
            if (linkFile.exists()) linkFile.delete()
            val target = rewriteSymlinkTarget(rawTarget, relLinkPath)
            runCatching { Os.symlink(target, linkFile.absolutePath) }
        }

        File(paths.stagingDir, "tmp").mkdirs()
        File(paths.stagingDir, "var/log/apt").mkdirs()
        File(paths.stagingDir, "var/cache/apt/archives/partial").mkdirs()
        File(paths.stagingDir, "var/lib/dpkg/updates").mkdirs()
        File(paths.stagingDir, "var/lib/dpkg/info").mkdirs()

        if (paths.prefixDir.exists()) {
            paths.prefixDir.deleteRecursively()
        }
        if (!paths.stagingDir.renameTo(paths.prefixDir)) {
            throw IllegalStateException("Failed to activate extracted prefix")
        }

        onProgress("Configuring apt, dpkg wrapper, and W^X shims...")
        writeAptConfig()
        installDpkgWrapperFromAsset()
        writeShellInitFiles()
        paths.syncProviderFiles(config)
        LinkerShimGenerator.ensureShims(paths, force = true)
        paths.bootstrapMarker.writeText("bootstrap-2025.03.28-r1+apt-android-7\n")
        onProgress("Linux prefix ready.")
    }

    private fun openBootstrapStream(onProgress: (String) -> Unit): InputStream {
        val hasAsset = runCatching {
            context.assets.open(BOOTSTRAP_ASSET).close()
            true
        }.getOrDefault(false)
        if (hasAsset) {
            onProgress("Extracting bundled Termux bootstrap...")
            return context.assets.open(BOOTSTRAP_ASSET)
        }

        val cached = File(context.cacheDir, BOOTSTRAP_ASSET)
        if (cached.isFile && sha256(cached).equals(BOOTSTRAP_SHA256, ignoreCase = true)) {
            onProgress("Using cached bootstrap archive...")
            return FileInputStream(cached)
        }

        onProgress("Downloading Termux bootstrap (~28 MB)...")
        val conn = (URL(BOOTSTRAP_FALLBACK_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        conn.connect()
        if (conn.responseCode !in 200..299) {
            throw IllegalStateException("Bootstrap download failed: HTTP ${conn.responseCode}")
        }
        val tmp = File(context.cacheDir, "$BOOTSTRAP_ASSET.tmp")
        conn.inputStream.use { ins ->
            FileOutputStream(tmp).use { out ->
                ins.copyTo(out)
            }
        }
        val actual = sha256(tmp)
        if (!actual.equals(BOOTSTRAP_SHA256, ignoreCase = true)) {
            tmp.delete()
            throw IllegalStateException("Bootstrap SHA-256 mismatch: $actual")
        }
        tmp.renameTo(cached)
        return FileInputStream(cached)
    }

    private fun rewriteSymlinkTarget(rawTarget: String, relLinkPath: String): String {
        if (!rawTarget.startsWith(TERMUX_USR_SLASH)) return rawTarget
        val inside = rawTarget.removePrefix(TERMUX_USR_SLASH)
        val depth = relLinkPath.trim('/').split('/').dropLast(1).count { it.isNotEmpty() }
        return "../".repeat(depth) + inside
    }

    private fun rewriteTextPathsIfNeeded(file: File, rel: String): Boolean {
        if (file.length() > 2L * 1024L * 1024L || file.length() == 0L) return false
        val bytes = file.readBytes()
        val isElf = bytes.size >= 4 &&
            bytes[0] == 0x7f.toByte() &&
            bytes[1] == 'E'.code.toByte() &&
            bytes[2] == 'L'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
        if (isElf) return false

        val looksText = rel.startsWith("etc/") ||
            rel.startsWith("bin/") ||
            rel.startsWith("libexec/") ||
            rel.endsWith(".sh") ||
            rel.endsWith(".conf") ||
            rel.endsWith(".list") ||
            (bytes.size >= 2 && bytes[0] == '#'.code.toByte() && bytes[1] == '!'.code.toByte())
        if (!looksText) return false

        // Skip files containing NUL bytes so binary data files are untouched.
        if (bytes.any { it == 0.toByte() }) return false

        val text = bytes.toString(Charsets.UTF_8)
        if (!text.contains(TERMUX_PKG)) return true

        val updated = text
            .replace(TERMUX_USR, paths.prefixDir.absolutePath)
            .replace(TERMUX_HOME, paths.homeDir.absolutePath)
        file.writeText(updated)
        return true
    }

    private fun shouldBeExecutable(rel: String, file: File, isText: Boolean): Boolean {
        if (rel.startsWith("bin/") || rel.startsWith("libexec/")) return true
        if (rel.startsWith("lib/") && (rel.endsWith(".so") || rel.contains(".so."))) return true
        if (isText) {
            val head = runCatching {
                file.inputStream().use { ins ->
                    val b = ByteArray(2)
                    if (ins.read(b) == 2 && b[0] == '#'.code.toByte() && b[1] == '!'.code.toByte()) true else false
                }
            }.getOrDefault(false)
            if (head) return true
        }
        return false
    }

    private fun writeAptConfig() {
        val prefix = paths.prefixDir.absolutePath
        val aptConfDir = File(paths.prefixDir, "etc/apt/apt.conf.d").apply { mkdirs() }
        val confBody = buildString {
            appendLine("// Generated by AgentEnv to root apt/dpkg inside $prefix")
            appendLine("Dir \"$prefix/\";")
            appendLine("Dir::State \"$prefix/var/lib/apt/\";")
            appendLine("Dir::State::status \"$prefix/var/lib/dpkg/status\";")
            appendLine("Dir::Cache \"$prefix/var/cache/apt/\";")
            appendLine("Dir::Etc \"$prefix/etc/apt/\";")
            appendLine("Dir::Log \"$prefix/var/log/apt/\";")
            appendLine("Dir::Bin::dpkg \"$prefix/bin/dpkg\";")
            appendLine("Acquire::AllowInsecureRepositories \"false\";")
        }
        File(paths.prefixDir, "etc/apt/apt.conf").writeText(confBody)
        File(aptConfDir, "99-agentenv.conf").writeText(confBody)
    }

    private fun installDpkgWrapperFromAsset() {
        val prefix = paths.prefixDir.absolutePath
        val pkgName = paths.packageName
        val shareDir = File(paths.prefixDir, "share/agentenv").apply { mkdirs() }
        val profileDir = File(paths.prefixDir, "etc/profile.d").apply { mkdirs() }

        val template = context.assets.open("scripts/dpkg-wrapper.sh").bufferedReader().use { it.readText() }
        val rendered = template
            .replace("__PREFIX__", prefix)
            .replace("__APP_PKG__", pkgName)

        val storedWrapper = File(shareDir, "dpkg-wrapper.sh")
        storedWrapper.writeText(rendered)
        runCatching { Os.chmod(storedWrapper.absolutePath, 0x1ED) }

        val dpkgBin = File(paths.prefixDir, "bin/dpkg")
        val dpkgReal = File(paths.prefixDir, "bin/dpkg-real")
        if (dpkgBin.exists() && !dpkgReal.exists()) {
            val isScript = dpkgBin.inputStream().use { ins ->
                val b = ByteArray(2)
                ins.read(b) == 2 && b[0] == '#'.code.toByte() && b[1] == '!'.code.toByte()
            }
            if (!isScript) {
                dpkgBin.renameTo(dpkgReal)
                runCatching { Os.chmod(dpkgReal.absolutePath, 0x1ED) }
            }
        }
        if (dpkgReal.exists()) {
            storedWrapper.copyTo(dpkgBin, overwrite = true)
            runCatching { Os.chmod(dpkgBin.absolutePath, 0x1ED) }
        }

        val restoreScript = File(shareDir, "restore-dpkg-wrapper.sh")
        restoreScript.writeText(
            """
            #!$prefix/bin/bash
            PREFIX=$prefix
            WRAPPER="$prefix/share/agentenv/dpkg-wrapper.sh"
            [ -f "${'$'}WRAPPER" ] || exit 0
            if [ -f "${'$'}PREFIX/bin/dpkg" ]; then
              first2=$(head -c 2 "${'$'}PREFIX/bin/dpkg" 2>/dev/null || true)
              if [ "${'$'}first2" != "#!" ]; then
                mv -f "${'$'}PREFIX/bin/dpkg" "${'$'}PREFIX/bin/dpkg-real" 2>/dev/null || true
                cp "${'$'}WRAPPER" "${'$'}PREFIX/bin/dpkg" 2>/dev/null || true
                chmod 755 "${'$'}PREFIX/bin/dpkg" "${'$'}PREFIX/bin/dpkg-real" 2>/dev/null || true
              fi
            fi
            exit 0
            """.trimIndent() + "\n"
        )
        runCatching { Os.chmod(restoreScript.absolutePath, 0x1ED) }

        File(profileDir, "97-agentenv-dpkg-guard.sh").writeText(
            """
            if [ -f "$prefix/share/agentenv/restore-dpkg-wrapper.sh" ]; then
              bash "$prefix/share/agentenv/restore-dpkg-wrapper.sh" >/dev/null 2>&1 || true
            fi
            """.trimIndent() + "\n"
        )
        File(profileDir, "98-agentenv-provider.sh").writeText(
            """
            if [ -f "${'$'}HOME/.agentenv/provider.env" ]; then
              . "${'$'}HOME/.agentenv/provider.env"
            fi
            """.trimIndent() + "\n"
        )
    }

    private fun writeShellInitFiles() {
        val prefix = paths.prefixDir.absolutePath
        val bashrc = File(paths.homeDir, ".bashrc")
        val marker = "# --- AgentEnv init ---"
        val initBlock = buildString {
            appendLine(marker)
            appendLine("[ -r \"$prefix/etc/agentenv-shims.sh\" ] && . \"$prefix/etc/agentenv-shims.sh\" 2>/dev/null")
            appendLine("for _f in \"$prefix\"/etc/profile.d/*.sh; do [ -r \"\$_f\" ] && . \"\$_f\" 2>/dev/null; done")
            appendLine("unset _f")
            appendLine("export PATH=\"\$HOME/.local/bin:$prefix/bin:/system/bin:/system/xbin\"")
            appendLine("# --- end AgentEnv init ---")
        }
        val existing = if (bashrc.isFile) bashrc.readText() else ""
        if (!existing.contains(marker)) {
            bashrc.writeText(initBlock + "\n" + existing)
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val BOOTSTRAP_ASSET = "bootstrap-aarch64.zip"
        private const val BOOTSTRAP_SHA256 =
            "c8d702b6f742935001c37cda81b8ac69504a95d5cf28f2899532dd8cd4b057eb"
        private const val BOOTSTRAP_FALLBACK_URL =
            "https://github.com/termux/termux-packages/releases/download/bootstrap-2025.03.28-r1+apt-android-7/bootstrap-aarch64.zip"
        private const val TERMUX_PKG = "com.termux"
        private const val TERMUX_USR = "/data/data/com.termux/files/usr"
        private const val TERMUX_USR_SLASH = "/data/data/com.termux/files/usr/"
        private const val TERMUX_HOME = "/data/data/com.termux/files/home"
    }
}
