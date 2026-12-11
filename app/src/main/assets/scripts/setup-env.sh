#!/usr/bin/env bash
# AgentEnv automatic first-run setup (idempotent).
# Installs Termux packages (nodejs, git, curl, openssl), Claude Code 2.1.112
# (pure-JS bionic-compatible build), Antigravity CLI (agy bionic build),
# and verifies dpkg wrapper + provider configuration hooks.

set -u
set -o pipefail

TOTAL_STEPS=6
STEP=0
say()  { echo "STEP $STEP/$TOTAL_STEPS: $*"; }
fail() { echo "AGENTENV_SETUP_FAIL step=$STEP reason=$1"; exit 1; }

CC_VERSION="2.1.112"
AGY_BASE_URL="https://antigravity-cli-auto-updater-974169037036.us-central1.run.app"
AGY_SCRIPT_URL="https://antigravity.google/cli/install.sh"

# Step 1: Preflight and dpkg wrapper verification
STEP=1; say "Checking prefix, dpkg wrapper, and environment"
[ -n "${PREFIX:-}" ] || fail "missing-PREFIX"
[ -n "${HOME:-}" ] || fail "missing-HOME"
[ -d "$PREFIX/bin" ] || fail "missing-prefix-bin"

if [ -f "$PREFIX/etc/agentenv-shims.sh" ]; then
    . "$PREFIX/etc/agentenv-shims.sh" 2>/dev/null || true
fi

if [ -x "$PREFIX/bin/dpkg" ] && head -c 2 "$PREFIX/bin/dpkg" 2>/dev/null | grep -q '#!'; then
    echo "dpkg wrapper active"
else
    echo "WARN: dpkg wrapper missing or not a script"
fi

if command -v apt-mark >/dev/null 2>&1; then
    apt-mark hold dpkg >/dev/null 2>&1 || true
fi

# Step 2: Core packages via pkg / apt
STEP=2; say "Installing Node.js, git, curl, and TLS certs"
NEED_PKGS=0
for tool in node npm git curl openssl; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        NEED_PKGS=1
        break
    fi
done
[ -f "$PREFIX/etc/tls/cert.pem" ] || NEED_PKGS=1

if [ "$NEED_PKGS" -eq 1 ]; then
    if command -v pkg >/dev/null 2>&1; then
        DEBIAN_FRONTEND=noninteractive pkg update -y || apt-get update -y || fail "pkg-update-failed"
        DEBIAN_FRONTEND=noninteractive pkg install -y nodejs git curl openssl ca-certificates || fail "pkg-install-failed"
    elif command -v apt-get >/dev/null 2>&1; then
        apt-get update -y || fail "apt-update-failed"
        DEBIAN_FRONTEND=noninteractive apt-get install -y nodejs git curl openssl ca-certificates || fail "apt-install-failed"
    else
        fail "no-pkg-or-apt"
    fi
else
    echo "Core packages already installed (node, npm, git, curl)"
fi

command -v node >/dev/null 2>&1 || fail "node-missing"
command -v npm >/dev/null 2>&1 || fail "npm-missing"
echo "node: $(node --version 2>&1), npm: $(npm --version 2>&1)"

# Step 3: Claude Code pinned to 2.1.112 (pure-JS bionic build)
STEP=3; say "Installing Claude Code $CC_VERSION (bionic pure-JS)"
CC_OK=0
if command -v claude >/dev/null 2>&1; then
    if claude --version 2>/dev/null | grep -q "$CC_VERSION"; then
        CC_OK=1
        echo "Claude Code $CC_VERSION already installed"
    fi
fi

if [ "$CC_OK" -eq 0 ]; then
    npm install -g --force "@anthropic-ai/claude-code@$CC_VERSION" || fail "claude-install-failed"
fi

CLI_JS="$PREFIX/lib/node_modules/@anthropic-ai/claude-code/cli.js"
[ -f "$CLI_JS" ] || fail "claude-cli-js-missing"
if [ -f "$CLI_JS" ]; then
    CLI_SIZE="$(wc -c < "$CLI_JS" 2>/dev/null || echo 0)"
    if [ "$CLI_SIZE" -lt 1000000 ] 2>/dev/null; then
        fail "claude-cli-js-too-small-$CLI_SIZE"
    fi
    echo "Claude Code cli.js verified ($CLI_SIZE bytes)"
fi

mkdir -p "$PREFIX/etc/profile.d"
cat > "$PREFIX/etc/profile.d/95-agentenv-claude-repair.sh" <<'REPAIR_EOF'
_agentenv_claude_repair() {
    _cli="$PREFIX/lib/node_modules/@anthropic-ai/claude-code/cli.js"
    [ -f "$_cli" ] || return 0
    _size=$(wc -c < "$_cli" 2>/dev/null || echo 0)
    # Healthy pure-JS build: nothing to do (checked every login, so a later
    # bad upgrade is still caught and repaired).
    [ "$_size" -ge 1000000 ] 2>/dev/null && return 0
    # Broken launcher build. Retry at most once per 6h so an offline phone
    # does not stall every shell on a failing npm install.
    _retry="$HOME/.agentenv/.claude-repair-attempt"
    if [ -f "$_retry" ]; then
        _now=$(date +%s 2>/dev/null || echo 0)
        _last=$(cat "$_retry" 2>/dev/null || echo 0)
        case "$_last" in ''|*[!0-9]*) _last=0 ;; esac
        [ $((_now - _last)) -lt 21600 ] 2>/dev/null && return 0
    fi
    command -v npm >/dev/null 2>&1 || return 0
    mkdir -p "$HOME/.agentenv" 2>/dev/null
    date +%s > "$_retry" 2>/dev/null
    npm install -g --force @anthropic-ai/claude-code@2.1.112 >/dev/null 2>&1 || true
}
_agentenv_claude_repair
unset -f _agentenv_claude_repair 2>/dev/null
REPAIR_EOF

# Step 4: Antigravity CLI (agy bionic android_arm64 build)
STEP=4; say "Installing Antigravity CLI (agy)"
LOCAL_BIN="$HOME/.local/bin"
AGY_BIN="$LOCAL_BIN/agy"
mkdir -p "$LOCAL_BIN"

AGY_OK=0
if [ -x "$AGY_BIN" ]; then
    if "$AGY_BIN" --version >/dev/null 2>&1; then
        AGY_OK=1
        echo "agy already present and working: $("$AGY_BIN" --version 2>/dev/null | head -n1)"
    else
        echo "agy present but not runnable; reinstalling"
        mv -f "$AGY_BIN" "$AGY_BIN.broken" 2>/dev/null || rm -f "$AGY_BIN"
    fi
fi
if [ "$AGY_OK" -eq 1 ]; then
    :
else
    case "$(uname -m)" in
        aarch64|arm64) ARCH="arm64" ;;
        x86_64|amd64)  ARCH="amd64" ;;
        *)             ARCH="arm64" ;;
    esac
    PLATFORM="android_${ARCH}"
    MANIFEST_URL="$AGY_BASE_URL/manifests/${PLATFORM}.json"
    STAGING="$HOME/.cache/antigravity/staging"
    mkdir -p "$STAGING"

    manifest_json="$(curl -fsSL "$MANIFEST_URL" 2>/dev/null || true)"
    if [ -n "$manifest_json" ]; then
        agy_url="$(printf '%s' "$manifest_json" | sed -n 's/.*"url"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')"
        agy_sha512="$(printf '%s' "$manifest_json" | sed -n 's/.*"sha512"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')"
        if [ -n "$agy_url" ] && [ -n "$agy_sha512" ]; then
            payload="$STAGING/agy.payload"
            if curl -fsSL -o "$payload" "$agy_url"; then
                actual_sha="$(sha512sum "$payload" | cut -d' ' -f1 || true)"
                if [ "$actual_sha" = "$agy_sha512" ]; then
                    case "$agy_url" in
                        *.tar.gz*)
                            tar -xzf "$payload" -C "$STAGING" antigravity && cp "$STAGING/antigravity" "$AGY_BIN" || echo "WARN: agy payload extract failed"
                            ;;
                        *)
                            cp "$payload" "$AGY_BIN" || echo "WARN: agy payload copy failed"
                            ;;
                    esac
                    chmod 755 "$AGY_BIN" 2>/dev/null || true
                    [ -x "$AGY_BIN" ] && echo "agy installed via bionic manifest ($PLATFORM)"
                else
                    echo "WARN: agy checksum mismatch; skipping"
                fi
            fi
            rm -rf "$STAGING" 2>/dev/null || true
        fi
    fi

    if [ -f "$AGY_BIN" ] && ! "$AGY_BIN" --version >/dev/null 2>&1; then
        echo "agy installed but not runnable; trying official installer fallback"
        mv -f "$AGY_BIN" "$AGY_BIN.broken" 2>/dev/null || rm -f "$AGY_BIN"
    fi
    if [ ! -f "$AGY_BIN" ]; then
        echo "Trying official agy installer fallback..."
        curl -fsSL "$AGY_SCRIPT_URL" | bash -s -- --dir "$LOCAL_BIN" || echo "WARN: agy install deferred (check network/auth later)"
    fi
fi

# Step 5: Extra everyday tools (best-effort: agents lean on python/ssh/rg,
# but a failure here must never block the core Claude/agy setup above).
STEP=5; say "Installing extra tools (python, openssh, ripgrep)"
EXTRA_PKGS=""
command -v python3 >/dev/null 2>&1 || EXTRA_PKGS="$EXTRA_PKGS python"
command -v ssh >/dev/null 2>&1 || EXTRA_PKGS="$EXTRA_PKGS openssh"
command -v rg >/dev/null 2>&1 || EXTRA_PKGS="$EXTRA_PKGS ripgrep"
if [ -n "$EXTRA_PKGS" ]; then
    if command -v pkg >/dev/null 2>&1; then
        DEBIAN_FRONTEND=noninteractive pkg install -y $EXTRA_PKGS || echo "WARN: extra tools install deferred ($EXTRA_PKGS); core setup unaffected"
    elif command -v apt-get >/dev/null 2>&1; then
        DEBIAN_FRONTEND=noninteractive apt-get install -y $EXTRA_PKGS || echo "WARN: extra tools install deferred ($EXTRA_PKGS); core setup unaffected"
    fi
else
    echo "Extra tools already installed (python3, ssh, rg)"
fi
echo "python: $(python3 --version 2>&1 || echo missing), rg: $(rg --version 2>/dev/null | head -n1 || echo missing)"

# Step 6: Verify provider config hook (user values never reset)
STEP=6; say "Verifying provider configuration hook"
if [ -f "$HOME/.agentenv/provider.env" ]; then
    . "$HOME/.agentenv/provider.env" 2>/dev/null || true
    echo "Provider env loaded (ANTHROPIC_BASE_URL=${ANTHROPIC_BASE_URL:-unset}, MODEL=${ANTHROPIC_MODEL:-unset})"
else
    echo "Provider env will be written from Settings on save"
fi

echo "AGENTENV_SETUP_OK"
exit 0
