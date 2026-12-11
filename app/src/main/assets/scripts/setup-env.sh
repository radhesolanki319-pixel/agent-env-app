#!/usr/bin/env bash
# AgentEnv automatic first-run setup (idempotent).
# Installs Termux packages (python, git, curl, openssl) and the original
# Hermes agent (user order 2026-12-11: Claude Code + Antigravity removed),
# and verifies dpkg wrapper + provider configuration hooks.

set -u
set -o pipefail

TOTAL_STEPS=6
STEP=0
say()  { echo "STEP $STEP/$TOTAL_STEPS: $*"; }
fail() { echo "AGENTENV_SETUP_FAIL step=$STEP reason=$1"; exit 1; }

HERMES_REPO="https://github.com/radhesolanki319-pixel/Hermes-agent-.git"
HERMES_DIR="$HOME/hermes-agent"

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
STEP=2; say "Installing Python, git, curl, and TLS certs"
NEED_PKGS=0
for tool in python3 git curl openssl; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        NEED_PKGS=1
        break
    fi
done
[ -f "$PREFIX/etc/tls/cert.pem" ] || NEED_PKGS=1

if [ "$NEED_PKGS" -eq 1 ]; then
    if command -v pkg >/dev/null 2>&1; then
        DEBIAN_FRONTEND=noninteractive pkg update -y || apt-get update -y || fail "pkg-update-failed"
        DEBIAN_FRONTEND=noninteractive pkg install -y python git curl openssl ca-certificates || fail "pkg-install-failed"
    elif command -v apt-get >/dev/null 2>&1; then
        apt-get update -y || fail "apt-update-failed"
        DEBIAN_FRONTEND=noninteractive apt-get install -y python git curl openssl ca-certificates || fail "apt-install-failed"
    else
        fail "no-pkg-or-apt"
    fi
else
    echo "Core packages already installed (python3, git, curl)"
fi

command -v python3 >/dev/null 2>&1 || fail "python-missing"
echo "python: $(python3 --version 2>&1)"

# Step 3: Original Hermes agent (clone + pip install, automatic)
STEP=3; say "Installing Hermes Agent (original)"
# Remove old Claude Code / Antigravity leftovers from earlier setups.
rm -rf "$PREFIX/lib/node_modules/@anthropic-ai" "$HOME/.local/bin/agy" \
       "$PREFIX/etc/profile.d/95-agentenv-claude-repair.sh" 2>/dev/null || true
if [ -d "$HERMES_DIR/.git" ]; then
    git -C "$HERMES_DIR" pull --ff-only >/dev/null 2>&1 || echo "WARN: hermes update deferred"
else
    git clone --depth 1 "$HERMES_REPO" "$HERMES_DIR" || fail "hermes-clone-failed"
fi
python3 -m pip install --upgrade pip >/dev/null 2>&1 || true
# Full deps first; if a pinned dep has no phone wheel, fall back to
# no-deps + best-effort core deps so chat still works.
if ! python3 -m pip install -e "$HERMES_DIR"; then
    echo "WARN: full deps failed; trying lean install"
    python3 -m pip install -e "$HERMES_DIR" --no-deps || fail "hermes-install-failed"
    python3 -m pip install openai httpx requests python-dotenv rich prompt_toolkit \
        pydantic tenacity jinja2 croniter certifi || echo "WARN: some core deps deferred"
fi
mkdir -p "$HOME/.local/bin" "$HOME/.hermes"
HERMES_BIN="$(command -v hermes || true)"
[ -n "$HERMES_BIN" ] || HERMES_BIN="$PREFIX/bin/hermes"
[ -x "$HERMES_BIN" ] || fail "hermes-bin-missing"
ln -sf "$HERMES_BIN" "$HOME/.local/bin/hermes" 2>/dev/null || true
echo "hermes installed: $HERMES_BIN"

# Step 4: Verify Hermes runs
STEP=4; say "Verifying Hermes Agent"
if "$HOME/.local/bin/hermes" --version >/dev/null 2>&1 || "$HOME/.local/bin/hermes" --help >/dev/null 2>&1; then
    echo "hermes runs OK"
else
    echo "WARN: hermes present but --version/--help failed; chat will surface the real error"
fi

# Step 5: Extra everyday tools (best-effort: agents lean on python/ssh/rg,
# but a failure here must never block the core Hermes setup above).
STEP=5; say "Installing extra tools (python, openssh, ripgrep)"
EXTRA_PKGS=""
command -v ssh >/dev/null 2>&1 || true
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
