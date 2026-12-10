#!__PREFIX__/bin/bash
# dpkg wrapper for AgentEnv (package __APP_PKG__)
# Rewrites upstream Termux .deb payloads containing data/data/com.termux/...
# to data/data/__APP_PKG__/... before forwarding to dpkg-real.

PREFIX="__PREFIX__"
DPKG_REAL="$PREFIX/bin/dpkg-real"
DPKG_DEB="$PREFIX/bin/dpkg-deb"
LOG="${HOME:-$PREFIX/../home}/.agentenv/logs/dpkg_wrapper.log"

mkdir -p "$(dirname "$LOG")" 2>/dev/null || true

log() {
    printf '%s\n' "$*" >> "$LOG" 2>/dev/null || true
}

pick_linker() {
    if [ -x /system/bin/linker64 ]; then
        printf '%s' /system/bin/linker64
    elif [ -x /apex/com.android.runtime/bin/linker64 ]; then
        printf '%s' /apex/com.android.runtime/bin/linker64
    elif [ -x /system/bin/linker ]; then
        printf '%s' /system/bin/linker
    fi
}

run_elf() {
    local bin="$1"
    shift
    if [ -x "$bin" ] && "$bin" --version >/dev/null 2>&1; then
        "$bin" "$@"
        return $?
    fi
    local linker
    linker="$(pick_linker)"
    if [ -n "$linker" ]; then
        "$linker" "$bin" "$@"
        return $?
    fi
    "$bin" "$@"
}

has_deb=0
for a in "$@"; do
    case "$a" in
        *.deb)
            if [ -f "$a" ]; then
                has_deb=1
                break
            fi
            ;;
    esac
done

if [ "$has_deb" -eq 0 ]; then
    run_elf "$DPKG_REAL" "$@"
    exit $?
fi

mkdir -p "$PREFIX/tmp" 2>/dev/null || true
WORK="$(mktemp -d "$PREFIX/tmp/dpkg-rewrite.XXXXXX")" || {
    log "FAIL mktemp: passing unmodified args"
    run_elf "$DPKG_REAL" "$@"
    exit $?
}
trap 'rm -rf "$WORK"' EXIT

new_args=()
i=0
for a in "$@"; do
    case "$a" in
        *.deb)
            rewritten=""
            if [ -f "$a" ]; then
                need=1
                if listing="$(run_elf "$DPKG_DEB" -c "$a" 2>/dev/null)"; then
                    case "$listing" in
                        *data/data/com.termux/*) need=1 ;;
                        *) need=0 ;;
                    esac
                else
                    log "WARN dpkg-deb -c failed, attempting rewrite: $a"
                fi
                if [ "$need" -eq 1 ]; then
                    i=$((i + 1))
                    root="$WORK/root$i"
                    out="$WORK/rewritten$i.deb"
                    mkdir -p "$root"
                    if ! run_elf "$DPKG_DEB" -R "$a" "$root" >/dev/null 2>&1; then
                        log "FAIL dpkg-deb -R: $a"
                    elif [ ! -d "$root/data/data/com.termux" ]; then
                        log "INFO no data/data/com.termux dir in $a"
                    else
                        mv "$root/data/data/com.termux" "$root/data/data/__APP_PKG__"
                        chmod 755 "$root" "$root/DEBIAN" 2>/dev/null || true
                        find "$root" -type d -exec chmod 755 {} + 2>/dev/null || true
                        for s in preinst postinst prerm postrm config; do
                            if [ -f "$root/DEBIAN/$s" ]; then
                                chmod 755 "$root/DEBIAN/$s" 2>/dev/null || true
                            fi
                        done
                        # -I: text files only. sed on an ELF binary with a longer
                        # package name shifts offsets and corrupts it.
                        grep -rIl 'com\.termux' "$root" 2>/dev/null | while IFS= read -r f; do
                            sed -i 's|com\.termux|__APP_PKG__|g' "$f" 2>/dev/null || true
                        done
                        find "$root" -type l 2>/dev/null | while IFS= read -r l; do
                            t="$(readlink "$l")"
                            case "$t" in
                                *com.termux*)
                                    ln -snf "$(printf '%s' "$t" | sed 's|com\.termux|__APP_PKG__|g')" "$l" 2>/dev/null || true
                                    ;;
                            esac
                        done
                        if [ -f "$root/DEBIAN/md5sums" ]; then
                            ( cd "$root" && find data -type f -print0 | LC_ALL=C sort -z \
                                | xargs -0 md5sum > DEBIAN/md5sums.tmp \
                                && mv DEBIAN/md5sums.tmp DEBIAN/md5sums ) 2>/dev/null || true
                        fi
                        if run_elf "$DPKG_DEB" -Zgzip -z1 --build "$root" "$out" >/dev/null 2>&1; then
                            rewritten="$out"
                        else
                            log "FAIL dpkg-deb --build: $a"
                        fi
                        rm -rf "$root" 2>/dev/null || true
                    fi
                fi
            fi
            if [ -n "$rewritten" ]; then
                new_args+=("$rewritten")
            else
                new_args+=("$a")
            fi
            ;;
        *)
            new_args+=("$a")
            ;;
    esac
done

run_elf "$DPKG_REAL" "${new_args[@]}"
exit $?
