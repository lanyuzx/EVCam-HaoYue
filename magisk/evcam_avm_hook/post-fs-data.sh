#!/system/bin/sh
# EVCam AVM hook: post-fs-data entry.
#
# Runs as soon as Magisk has mounted the module overlay, which is before init
# starts the remaining services. The hook library and the "ready" marker are
# published here so the ecarx_avm wrapper can let the stock AVM start with the
# hook from the very first boot.
#
# This script never touches the running ecarx_avm service: a runtime restart
# breaks the stock camera pipeline on this firmware (see docs/23款_全量测试_20261205.md).
MOD=${0%/*}
HOOK=/vendor/lib64/evcam_avm_hook.so
READY=/dev/.evcam_avm_ready
LOG=/data/adb/evcam_avm_boot.log

log() {
    echo "$(date '+%m-%d %H:%M:%S') post-fs-data $*" >> "$LOG"
}

# Only the firmware this package was built for.
[ "$(getprop ro.build.fingerprint)" = \
    'ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/226:user/dev-keys' ] || exit 0

# A disabled/removed module must leave the stock AVM untouched.
[ -e "$MOD/disable" ] || [ -e "$MOD/remove" ] && exit 0

if [ -f "$HOOK" ]; then
    chmod 0644 "$HOOK" 2>/dev/null
    : > "$READY" && chmod 0644 "$READY"
    log "ready marker published (hook present)"
else
    # Missing library: let the wrapper fall back to the stock binary.
    rm -f "$READY"
    log "hook library missing, stock AVM will start unchanged"
fi
exit 0
