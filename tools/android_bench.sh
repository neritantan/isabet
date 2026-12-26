#!/usr/bin/env bash
# One Android bench run (debug build's BenchActivity): starts it over adb with the
# given extras, waits for "DONE <tag>" (the activity has closed the camera by then),
# pulls bench/<tag>/ to $ISABET_DATA/derived/android_bench/<session>/<tag>/ and
# deletes it from the phone. Uses the phone's front camera: see AGENTS.md rule 2.
#
#   tools/android_bench.sh <session> <tag> [am start extras...]
#   tools/android_bench.sh s1 cx30 --es backend camerax --ei fps 30
set -euo pipefail
session=$1
tag=$2
shift 2
pkg=org.isabet.app
data=${ISABET_DATA:-/srv/isabet-data}
out=$data/derived/android_bench/$session
mkdir -p "$out"
phone_dir=/sdcard/Android/data/$pkg/files/bench/$tag

adb logcat -c
adb shell am start -W -n $pkg/.BenchActivity --es tag "$tag" "$@" >/dev/null
seconds=${BENCH_WAIT_S:-60} # how long to wait for DONE
for _ in $(seq 1 $((seconds * 4))); do
    if adb logcat -d -s IsabetBench:I | grep -q "DONE $tag"; then break; fi
    if adb logcat -d -s AndroidRuntime:E | grep -q "FATAL EXCEPTION"; then break; fi
    sleep 0.25
done
adb logcat -d -s IsabetBench:I IsabetPipe:* IsabetCam2:* IsabetCamX:* AndroidRuntime:E >"$out/$tag.logcat.txt" || true
if ! grep -q "DONE $tag" "$out/$tag.logcat.txt"; then
    echo "no DONE for $tag after ${seconds}s; stopping the app" >&2
    adb shell am force-stop $pkg
fi
rm -rf "${out:?}/$tag"
adb pull "$phone_dir" "$out/" >/dev/null
adb shell rm -rf "$phone_dir"
# The camera must be closed (CameraX closes it a moment after unbinding): wait up
# to 5 s for every device to report closed, else force-stop the app.
closed=0
for _ in $(seq 1 20); do
    if ! adb shell dumpsys media.camera | grep -qE 'Device [0-9]+ is open'; then closed=1; break; fi
    sleep 0.25
done
if [ $closed = 0 ]; then
    echo "a camera is still open after $tag; force-stopping $pkg" >&2
    adb shell am force-stop $pkg
fi
echo "camera closed: $closed"
grep -E "STARTED|DONE|E Isabet|FATAL" "$out/$tag.logcat.txt" | cut -c1-400 || true
