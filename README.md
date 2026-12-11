# AgentEnv (`com.agentenv.app`)

Sideload-only Android app with an embedded Termux-style bionic Linux environment where the **original Hermes Agent** runs natively inside the app behind a clean Muse-style dark chat UI.

---

## Architecture

1. **Home Screen = Muse-style Dark Chat (`MainActivity.kt`, `ChatAgentBridge.kt`, `ChatStore.kt`)**
   - Dark theme (`#0D0F14` background, `#2563EB` blue user bubbles, `#1F2430` dark-grey agent bubbles, simple `Message` input + Send/Stop).
   - Agent selector in the header (`Claude Code`, `Antigravity (agy)`, `Linux Shell`).
   - Sends prompts to the chosen CLI inside the app's private Linux prefix:
     - **Claude Code**: `node .../cli.js -p ... --output-format stream-json --include-partial-messages --verbose --model <model>` (with `--resume` session continuity).
     - **Antigravity (`agy`)**: `agy --input-format stream-json --output-format stream-json --dangerously-skip-permissions` (writes JSON user event to stdin, streams `step_update` `text_delta` / `result` events).
     - **Linux Shell**: runs `bash -c` directly for quick diagnostics.
   - `OutputSanitizer.kt` strips ANSI CSI/OSC/control sequences so only clean readable text appears in chat bubbles.

2. **Bootstrap Handling & Package-Name Compatibility (`BootstrapInstaller.kt`, `dpkg-wrapper.sh`)**
   - **Bundled vs Download Decision**: The official Termux `bootstrap-aarch64.zip` (`2025.03.28-r1+apt-android-7`, 29,388,903 bytes / ~28 MB, SHA-256 `c8d702b6f742935001c37cda81b8ac69504a95d5cf28f2899532dd8cd4b057eb`) is bundled directly in `app/src/main/assets/bootstrap-aarch64.zip` (`noCompress` in Gradle).
     - Why bundled: ~28 MB keeps the APK ~32-35 MB total while guaranteeing reliable, fast offline extraction on slow mobile connections. A SHA-256-verified network fallback (`openBootstrapStream`) remains in `BootstrapInstaller.kt` if an asset-stripped build is ever used.
   - **Extraction & Symlink/Path Rewriting**:
     - Extracts to `files/usr.staging` with zip-slip checks, then atomically renames to `files/usr` (`$PREFIX`).
     - Parses `SYMLINKS.txt` (`target<-linkPath` using Termux's `←` separator) and rewrites `/data/data/com.termux/files/usr/...` targets to relative `../` symlinks via `Os.symlink`.
     - Rewrites `/data/data/com.termux/files/{usr,home}` in text scripts, `#!` shebangs, and `etc/apt/*` configs (skipping ELF binaries).
     - Sets POSIX permissions (`0755` on `bin/*`, `libexec/*`, `lib/*.so*`, and `#!` scripts via `Os.chmod`).
   - **Package-name `dpkg` wrapper**:
     - Because `com.agentenv.app` (16 chars) differs in length from `com.termux` (10 chars), upstream `.deb` packages unpacking to `data/data/com.termux/...` would fail with permission denied.
     - `BootstrapInstaller` moves stock `bin/dpkg` to `bin/dpkg-real`, installs `assets/scripts/dpkg-wrapper.sh` as `bin/dpkg`, writes `etc/apt/apt.conf` + `etc/apt/apt.conf.d/99-agentenv.conf`, and installs `etc/profile.d/97-agentenv-dpkg-guard.sh` to restore the wrapper if `dpkg` upgrades itself.

3. **Android 15 W^X Exec Restrictions & `targetSdk 28` (v0.3.0, `LinkerShimGenerator.kt`, `EnvPaths.kt`)**
   - This project configures `minSdk = 26`, `targetSdk = 28`, `compileSdk = 34` (sideload-only; changed from 34 in v0.3.0 per ENVIRONMENT_PLAN's device-proven AntiGem/Termux formula).
   - Starting at `targetSdk 29+` (including Android 15 with `targetSdk 34`), SELinux (`app_data_file`) denies direct `execve()` of binaries inside writable app-private directories (`/data/data/com.agentenv.app/files/usr/bin/*`).
   - **Implemented Mitigation**:
     - `EnvPaths.linkerPath()` detects Android 10+ (`Build.VERSION.SDK_INT >= Q`) and `ShellRunner` invokes `bash` through `/system/bin/linker64` (`/system/bin/linker64 $PREFIX/bin/bash ...`).
     - `LinkerShimGenerator` generates `$PREFIX/etc/agentenv-shims.sh` (sourced via `BASH_ENV` and `~/.bashrc`) defining bash wrapper functions for every ELF and script in `$PREFIX/bin`, `$PREFIX/bin/applets`, and `$HOME/.local/bin` so shell commands invoke `/system/bin/linker64` while preserving `argv[0]`.
     - `dpkg-wrapper.sh` also uses a `pick_linker` / `run_elf` helper so `dpkg-deb` and `dpkg-real` invoke via `/system/bin/linker64` if direct exec fails.
   - **Note on `targetSdk 28` alternative**: Sideload-only apps like AntiGem/Jenna and Termux often set `targetSdk = 28` so Android disables the W^X `app_data_file` exec restriction completely (important if native C/C++ child binaries spawn other binaries via raw `execve()` without going through bash). See *Risks / Unknowns* below.

4. **Process & Native PTY Layer (`app/src/main/cpp/pty.cpp`, `PtyBridge.kt`, `ShellRunner.kt`)**
   - `libagentpty.so` (built with CMake, `-Wl,-z,max-page-size=16384` for Android 15 16 KB page sizes) opens `/dev/ptmx`, sets UTF-8 line discipline (`IUTF8`), calls `setsid()` + `TIOCSCTTY`, and spawns the shell with `TIOCSWINSZ` resize support and process-group signaling.
   - `TerminalActivity.kt` falls back cleanly to `ProcessBuilder` pipes if `libagentpty.so` is unavailable.

5. **Automatic First-Run Setup (`SetupManager.kt`, `assets/scripts/setup-env.sh`)**
   - Starts automatically on first launch in `MainActivity.onCreate()` with zero manual steps.
   - Phase A (offline): extracts bundled bootstrap, links symlinks, writes `apt.conf`, installs `dpkg` wrapper, generates `linker64` shims, syncs `provider.env`.
   - Phase B (network, idempotent): runs `setup-env.sh` to install `nodejs`, `git`, `curl`, `openssl`, `ca-certificates`, **`@anthropic-ai/claude-code@2.1.112`** (verified `cli.js >= 1 MB` pure-JS bionic build + `profile.d` self-repair guard), and **`agy`** (Android `android_arm64` bionic build via SHA-512 verified manifest download), then regenerates shims.

6. **Settings & Provider Config (`AppSettings.kt`, `SettingsActivity.kt`)**
   - Defaults to FreeLLMAPI gateway `https://freellmapi-backup.onrender.com/v1` and model `qwen3-235b`, with **no hardcoded API key**.
   - Provider preset, base URL, model, and API key are user-editable, stored locally in `SharedPreferences`, never reset by setup/relaunch, and synced to `~/.agentenv/provider.env` (`0600`) and `~/.claude/settings.json`.

7. **Stable Signing (`app/debug.keystore`)**
   - Fixed debug keystore generated at `app/debug.keystore` (alias `agentenvdebug`, SHA-256 `A2:90:77:2A:62:4D:B7:F2:3D:C6:98:4E:34:E3:08:49:7C:7C:D2:ED:0E:5F:9A:1B:E1:17:0E:58:E5:20:9A:86`) and wired into both `debug` and `release` `signingConfigs` in `app/build.gradle.kts` so updates install over the top without uninstalling.

---

## What Is Built vs. Stubbed / Deferred

- **Built**:
  - Complete Gradle KTS Android project skeleton (`gradlew`, `settings.gradle.kts`, `build.gradle.kts`, `app/build.gradle.kts`, `.github/workflows/build.yml`).
  - Fixed `app/debug.keystore` wired to `signingConfigs.debug` and `release`.
  - Bundled `bootstrap-aarch64.zip` in `app/src/main/assets/`.
  - Native C++ JNI PTY library (`app/src/main/cpp/pty.cpp`, `CMakeLists.txt`).
  - Bootstrap extractor, symlink/shebang/apt rewriter, `dpkg-wrapper.sh`, `LinkerShimGenerator`, `EnvPaths`, `SetupManager`, `setup-env.sh`.
  - Chat UI (`MainActivity`), CLI streaming bridge (`ChatAgentBridge`), ANSI sanitizer (`OutputSanitizer`), persistent chat history (`ChatStore`), hidden `TerminalActivity`, and `SettingsActivity`.
  - **v0.24.0**: Claude Code + Antigravity REMOVED (user order 2026-12-11); setup now installs Python + original Hermes Agent (clone of radhesolanki319-pixel/Hermes-agent-, pip editable install, lean fallback), chat bridge runs `hermes -z <prompt> -m <model>` with `-c` session continuity, provider env mirrored to `~/.hermes/.env`, setup marker bumped so existing installs re-run setup automatically. Phone proof pending.
  - **v0.23.0**: settings paste hygiene (whitespace/newlines stripped from pasted API key/model/URL, scheme-less URL gets `https://` — stored choices themselves never reset), chat-history load caps (file over 8 MB preserved as `chat_history.bad.json` instead of OOM/stall on launch; per-bubble text and label capped on load too), and setup hardening (state updates lock-guarded so log/phase cannot overwrite each other, a setup process that closes output but never exits is killed after 60s so auto-retry fires, log rotation reads only the tail). Agent-agnostic.
  - **v0.22.0**: setup can no longer hang forever — a 15-min-silence watchdog kills a wedged apt/npm/curl setup so auto-retry actually fires (Retry taps during a hung run previously did nothing), and setup start is CAS-guarded so launch+Retry cannot run two setups over one prefix; chat bridge enforces one turn at a time itself (double-tap/retry race cannot spawn overlapping CLIs, `running` released before `onDone`, `onDone` exactly once); Linux Shell turns get the inactivity watchdog plus a 200k output cap (`yes`/huge `cat` cannot OOM the app; pipe keeps draining, truncation noted); non-JSON diagnostics bounded. Agent-agnostic.
  - **v0.21.0**: the three leftovers from the v0.20 agy review — Stop/watchdog/agy-result now kill the whole process tree (`ProcessTree.kt`, /proc descendant scan collected before the parent dies, SIGTERM then SIGKILL) so CLI grandchildren cannot linger holding the pipe; the bridge is process-wide (`AgentEnvApp.bridge`) and a recreated chat screen reattaches to the live turn (streaming bubble, timer, Stop) instead of seeing `isRunning()==false` and risking an overlapping turn, with recreation no longer stopping the CLI; chat-history saves are async + coalescing on a background writer (JSON+fsync off the main thread, `flush()` on pause so a background kill cannot lose the newest bubbles). Agent-agnostic.
  - **v0.20.0**: turn-running state is now tracked from `send()` until `onDone` (a Stop tap before the CLI process spawned was treated as a fresh send and could start an overlapping turn; a pre-spawn Stop is now honoured at spawn), chat-history load skips a single malformed entry instead of discarding the whole history (id-less entries get a fresh id), an empty agent reply shows a clear Hindi note with one-tap resend instead of a blank bubble, and the composer blocks prompts over 100k chars (the prompt travels in the CLI command line, OS-capped near 128 KB) keeping the draft. From an agy review pass: Stop/watchdog now close the stdout pipe so a grandchild holding it cannot wedge the turn forever, `agy` stdin writes are broken-pipe-safe (stale-resume recovery still runs), and an empty `agy` SUCCESS no longer reports our own SIGTERM (143) as a failure. Agent-agnostic.
  - **v0.19.0**: long-press menu grows — own messages can be loaded back into the composer to fix and resend (**Badal kar dobara bhejo**, old bubble stays, blocked mid-turn) and any bubble can be shared via the system share sheet; attachment 25 MB cap is now also enforced during the copy (providers that report no size can no longer fill app storage); chat-history load keeps only the newest 200 bubbles even from a hand-edited/restored file. Agent-agnostic.
  - **v0.18.0**: long-press a bubble now opens a menu (**Copy karo** / **Yeh message hatao** — delete just one message; blocked while that bubble is still streaming), chat-history load drops duplicate message ids, persisted bubble text is capped at 60k chars so one giant reply cannot bloat/slow every launch (in-memory text stays whole), and timestamps show the date (`dd MMM, HH:mm`) for messages not from today. Agent-agnostic.
  - **v0.17.0**: chat **search** (slim utility bar under the header: `Khoj` finds saved bubbles by word, results show who + snippet, tap jumps to that bubble with a brief highlight) and a **Neeche** (jump-to-bottom) chip for returning to the newest message after reading older ones mid-stream. `ChatStore.clear()` now marks history loaded before wiping, so a clear before first load can never resurrect old bubbles. Agent-agnostic.
  - **v0.16.0**: chat-history durability (atomic tmp+rename save so a kill mid-write never tears `chat_history.json`; an unreadable history is preserved as `chat_history.bad.json` instead of being silently overwritten; in-memory bubbles bounded at 200) and terminal **command history** (`Pichhla`/`Agla` chips cycle the last 100 submitted commands, persisted in `~/.agentenv/terminal_history.txt` — pipe mode has no shell history) plus a **Copy** chip (last 20k chars of terminal output to clipboard). Agent-agnostic: survives any future agent swap inside the Linux environment.
  - **v0.15.0**: setup also installs everyday agent tools (**python, openssh, ripgrep**) as a best-effort step — a failure there never blocks the core Claude/agy setup — and the Settings health check / phone test report now shows PYTHON/SSH/RG versions alongside NODE/CLAUDE/AGY. Setup hardening from an agy review pass: noninteractive pkg installs, TLS cert presence checked, missing `cli.js` is a hard setup failure (wrong npm prefix), agy payload extract/copy failures no longer print success, and a freshly installed `agy` that does not run is moved aside so the official-installer fallback fires.
  - **v0.14.0**: killed-turn recovery (streaming flag persisted, partial answers saved throttled every 3s; a turn that died with the process is healed on next launch — partial text kept, clear Hindi note, one-tap resend of its prompt; also heals old stuck "Thinking..." bubbles), partial **wake lock** in the keepalive service (screen-off no longer stalls long turns/setup; 2h hard cap), and a live **elapsed timer** on the chat status line (`● Soch raha hai · 1:23`) so long turns visibly tick.
  - **v0.13.0**: low-storage setup preflight (under ~700 MB free, setup stops before starting with a clear Hindi message instead of failing halfway in apt and auto-retrying), smart chat auto-scroll (streaming only follows when already near the bottom; reading older messages is no longer yanked down — own send/first load still jump), and terminal quick-keys (scrollable bar with Esc/↑/↓/Ctrl+D added for agy login and apt prompts on phone keyboards).
  - **v0.12.0**: setup **auto-retry** (failed first-run tool setup retries by itself after 45s/90s/180s with a clear banner; tapping Retry skips the wait — no parking on FAILED until the user notices), chat **inactivity watchdog** (Claude/agy turn with zero output for 12 min is killed and shown as a retryable error instead of "Thinking..." forever), and health-check/test-report **20s timeout** (a wedged CLI can no longer hang the report; partial output + `HEALTH_TIMEOUT` line instead).
  - **v0.11.0**: **voice reply** (Settings toggle, default off — finished Claude/agy answers read aloud via system TTS, Hindi-first, code fences/URLs/markdown skipped, 1500-char cap, any send/stop/mic tap silences it), Settings **Phone Test Report** share (app/Android versions, setup phase, agent/model/provider, health output, setup-log tail, last crash — API key never included, only "key set yes/no", whole text scrubbed for the stored key and common secret shapes, 12k cap), and setup-log rotation (512 KB cap, newest ~128 KB kept).
  - **v0.10.0**: chat **voice input** (`Mic` button, system speech recognizer Hindi-first, result lands in the draft — never auto-sends), **message timestamps** (small HH:mm under each bubble, persisted, old history without timestamps still loads), and **failed-turn retry** (error turn shows a tappable "dobara bhejne ke liye tap karo" line that resends the same prompt without duplicating the user bubble).
  - **v0.9.0**: turn-complete notification (long agent turn finishing while chat is backgrounded posts a tappable "jawab taiyaar hai" alert with a snippet; cancelled on resume, never fires while chat is on screen), Settings **Export Chat** (share visible bubbles as plain text — provider/key never included), and chat **draft persistence** (unsent message text saved per keystroke, restored on launch, cleared on send).
  - **v0.8.0**: chat **attach file** (`+` button, SAF picker, 25 MB cap, copied to `~/projects/attachments/`, relative path added to the message, partial copies deleted), **phone-files access** (Settings one-tap All-files-access / legacy permission, Termux-style `~/storage/{shared,downloads,dcim,pictures,music,movies,documents}` symlinks; backup + storage-size code never follows those symlinks), Settings one-tap **Linux package update** (`apt update && apt upgrade -y`, noninteractive + `--force-confold`, runs visibly in Terminal), and a `dpkg-wrapper.sh` fix (`grep -rIl` — text files only; sed on ELF binaries with the longer package name corrupted them).
  - **v0.7.0**: Claude Code permission-mode setting (acceptEdits default / bypass / default — headless chat has no approval prompt, so this decides whether edits run; stored, never reset), in-app **Check for App Update** (latest version read from `app/build.gradle.kts` on GitHub main — workflow file is not editable without the `workflow` OAuth scope — APK from latest release asset; download via browser, stable signature installs over the top).
  - **v0.6.0**: live tool-activity status line in chat (Claude `tool_use` / agy tool steps mapped to clean one-line labels, never raw tool JSON, not saved to history), markdown-lite agent bubbles (headings/**bold**/`code`/fenced blocks/bullets, markers hidden), Antigravity auth failures turned into the exact next step, and Settings one-tap **Antigravity Sign-in** (opens Terminal running `agy login`; the Google login taps stay the user's — WAITING_USER for first sign-in + phone test).
  - **v0.5.0**: `+ New` chat button (confirm dialog; clears saved bubbles + persisted Claude/agy session ids, files/settings untouched; blocked while a turn runs), long-press a bubble to copy it, Settings battery-unrestricted status + one-tap exemption request (OriginOS long-turn kill protection), and home backup/restore zip via the system file picker — API-key files (`provider.env`, `.claude/settings.json`) and caches are excluded both ways, restore has a zip-slip guard and regenerates provider files from current Settings so provider/model/key can never be reset by a restore.
  - **v0.4.0**: Claude/agy session ids persist in `~/.agentenv/` so conversations resume after app restart; a stale `--resume` id is cleared and the turn retried once fresh instead of erroring. `setup-env.sh` now verifies `agy --version` (broken binary is moved aside and reinstalled) and the Claude repair guard re-checks `cli.js` size on every login (old marker blocked repair after a later bad upgrade; failed repairs retry at most every 6h). Settings gained environment storage size + cache clear (apt/npm/`~/.cache` only; tools, chats, settings untouched).
- **Stubbed / Simplified for Milestone 1**:
  - `TerminalActivity` renders a scrolling ANSI-stripped console over PTY (does not include a full VT100 grid/canvas emulator for full-screen TUIs like `vim` or `htop`).
  - Only `arm64-v8a` Termux bootstrap (`bootstrap-aarch64.zip`) is bundled; `x86_64` ABI is listed in NDK filters for emulator builds, though running the Linux userland requires an `arm64-v8a` device (or swapping the asset for `bootstrap-x86_64.zip`).
  - ~~No background keepalive~~ — done: ref-counted `SetupService` foreground service + partial wake lock covers setup and agent turns (idle-stop not needed; it stops when work ends).
  - No `Hermes` installation/bridge yet (Milestone 1 focuses on Termux prefix + Node + Claude Code `2.1.112` + `agy`).

---

## How CI Builds the APK

Local Gradle builds are disabled in this VM sandbox due to Gradle daemon/RAM limits. CI builds via `.github/workflows/build.yml`:

1. Check out repository (ensure `app/src/main/assets/bootstrap-aarch64.zip` is present; SHA-256 `c8d702b6f742935001c37cda81b8ac69504a95d5cf28f2899532dd8cd4b057eb`).
2. Install JDK 17 (`temurin`), Android SDK Platform 34, Build-Tools `34.0.0`, CMake `3.22.1`, and Android NDK (`26.3.11579264`).
3. Run `./gradlew assembleDebug --no-daemon`.
4. Verify signature with `apksigner verify --print-certs app/build/outputs/apk/debug/app-debug.apk`.

---

## Honest Risks & Unknowns Needing On-Device Proof

1. **Subprocess `execve()` under `targetSdk 34` on Android 15**:
   - Invoking `bash` via `/system/bin/linker64` and wrapping commands in `agentenv-shims.sh` allows shell-executed commands to run under `targetSdk 34`.
   - **Resolved in v0.3.0**: switched to `targetSdk = 28` (proven sideload approach used by AntiGem/Jenna on the user's Android 15 phone), so native child `execve()` (apt→dpkg, node→rg/git, agy subprocesses) is no longer W^X-blocked. Still needs on-device proof with this exact APK.
2. **Gradle / C++ / Resource Build**:
   - All `.kt` files were compile-verified locally with standalone `kotlinc 1.9.20` against `android-34/android.jar`, and shell scripts were syntax-checked with `bash -n`.
   - Full Gradle APK linking, XML manifest/resource merging, and NDK `pty.cpp` compilation have **not** been executed locally (blocked by sandbox Gradle daemon/RAM limits) and require a CI or Android Studio build.
3. **`agy` & `claude@2.1.112` Runtime Behavior**:
   - `setup-env.sh` uses the official `android_arm64` manifest URL from `antigravity/install.sh` and `claude-code@2.1.112` pure-JS npm package; end-to-end streaming (`stream-json`) and `agy` interactive OAuth login on Android 15/OriginOS need on-device verification.
4. **Hardcoded `com.termux` strings inside `apt` / `curl` / `openssl` ELFs**:
   - `EnvPaths` overrides `APT_CONFIG`, `DPKG_ADMINDIR`, `SSL_CERT_FILE`, `CURL_CA_BUNDLE`, `NODE_EXTRA_CA_CERTS`, `OPENSSL_CONF`, `GIT_EXEC_PATH`, `GIT_TEMPLATE_DIR`, `GIT_CONFIG_NOSYSTEM`, and `LD_LIBRARY_PATH`. Whether any auxiliary Termux binary in `bootstrap-aarch64.zip` ignores env vars and probes `/data/data/com.termux` must be verified on-device via `TerminalActivity` (`Health` button).
