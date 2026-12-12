#!/usr/bin/env bash
# sim_avm_cycles.sh - run N AVM enter/exit cycles on the replay bench.
# Requires: userdebug emulator, app-standard-debug installed, mock asset APK, /data/local/tmp/capture.
# Usage: SERIAL=emulator-5554 CYCLES=3 ./tools/sim_avm_cycles.sh
set -euo pipefail

SERIAL="${SERIAL:-emulator-5554}"
CYCLES="${CYCLES:-3}"
HOLD="${HOLD:-4}"
GAP="${GAP:-16}"
OUT="${OUT:-docs/evidence/$(date +%Y%m%d)_sim_avm}"

if [[ "$SERIAL" != emulator-* ]]; then
  echo "refusing non-emulator serial: $SERIAL" >&2
  exit 2
fi

mkdir -p "$OUT"
adb -s "$SERIAL" logcat -c
adb -s "$SERIAL" shell am force-stop com.kooo.evcam
adb -s "$SERIAL" shell am start -n com.kooo.evcam/.MainActivity
for i in $(seq 1 30); do
  if adb -s "$SERIAL" logcat -d -s EvsRawClient:V | grep -q "connected to @evcam_evs"; then break; fi
  sleep 1
done

for i in $(seq 1 "$CYCLES"); do
  echo "cycle $i/$CYCLES"
  adb -s "$SERIAL" shell 'setprop VIDEO_REQUEST_AVM 0'
  sleep 1
  adb -s "$SERIAL" shell 'setprop VIDEO_REQUEST_AVM 1'
  sleep "$HOLD"
  adb -s "$SERIAL" shell 'setprop VIDEO_REQUEST_AVM 0'
  sleep "$GAP"
done

adb -s "$SERIAL" logcat -d > "$OUT/logcat.txt"
PAUSE=$(grep -c "AVM foreground, pause EVS recording" "$OUT/logcat.txt" || true)
LEFT=$(grep -c "AVM left, wait stable then resume" "$OUT/logcat.txt" || true)
RESUME=$(grep -c "reason=avm-resume" "$OUT/logcat.txt" || true)
KILL=$(grep -c "hook engine stopped for AVM" "$OUT/logcat.txt" || true)
TEXTBUSY=$(grep -c "Text file busy" "$OUT/logcat.txt" || true)
FATAL=$(grep -c "FATAL EXCEPTION" "$OUT/logcat.txt" || true)

cat > "$OUT/summary.txt" <<EOF
cycles=$CYCLES
pause=$PAUSE
avm_left=$LEFT
resume=$RESUME
hook_engine_stopped=$KILL
text_file_busy=$TEXTBUSY
fatal=$FATAL
EOF
cat "$OUT/summary.txt"
echo "evidence: $OUT/logcat.txt"
[ "$PAUSE" -ge "$CYCLES" ] && [ "$LEFT" -ge "$CYCLES" ] && [ "$RESUME" -ge "$CYCLES" ] \
  && [ "$KILL" -eq 0 ] && [ "$FATAL" -eq 0 ]
