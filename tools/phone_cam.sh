#!/usr/bin/env bash
# Phone front camera -> v4l2loopback device, through scrcpy (from PATH).
#
#   tools/phone_cam.sh normal   1920x1080 at 30 fps, rotated upright on the phone
#   tools/phone_cam.sh fast     1920x1080 high-speed (up to 120 fps), frames arrive
#                               sideways: record with `isabet record --rotate 270`
#
# Rotating on the phone (--capture-orientation) limits the camera to 30 fps, so
# fast mode leaves the frames as the sensor gives them. Stop with Ctrl+C.
# The device can be changed with PHONE_CAM_DEVICE (default /dev/video10).
# Uses the camera and the phone: run it yourself, at the machine.
set -euo pipefail

mode="${1:-}"
device="${PHONE_CAM_DEVICE:-/dev/video10}"

common=(
    --video-source=camera
    --camera-facing=front
    --camera-size=1920x1080
    --v4l2-sink="$device"
    --no-audio
    --no-video-playback
)

case "$mode" in
normal) extra=(--camera-fps=30 --capture-orientation=270) ;;
fast) extra=(--camera-high-speed --camera-fps=120) ;;
*)
    echo "usage: $0 normal|fast" >&2
    exit 2
    ;;
esac

if ! command -v scrcpy >/dev/null; then
    echo "scrcpy not found in PATH" >&2
    exit 1
fi
if [[ ! -e "$device" ]]; then
    echo "$device does not exist: is the v4l2loopback module loaded?" >&2
    exit 1
fi

echo "phone camera ($mode) -> $device"
exec scrcpy "${common[@]}" "${extra[@]}"
