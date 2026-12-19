"""Recording tool: `isabet record` (docs/plan.md §8, WP2)."""

from __future__ import annotations

import argparse
from pathlib import Path

from isabet.record.ids import InvalidIdError, id_kind
from isabet.record.meta import default_operator


def add_arguments(p: argparse.ArgumentParser) -> None:
    from isabet.io.camera import DEFAULT_DEVICE

    p.add_argument(
        "--id",
        required=True,
        dest="rec_id",
        help="P07_S2_T05, T1_P01_A30, T3_P01_L2_R03 or dev01",
    )
    p.add_argument(
        "--device", default=DEFAULT_DEVICE, help="V4L2 device (default %(default)s)"
    )
    p.add_argument("--width", type=int, default=1920)
    p.add_argument("--height", type=int, default=1080)
    p.add_argument(
        "--fps",
        type=float,
        default=60.0,
        help="requested fps; the real one is measured",
    )
    p.add_argument(
        "--rotate",
        type=int,
        choices=(0, 90, 180, 270),
        default=0,
        help="rotate camera frames clockwise by this many degrees before writing,"
        " so the recording is upright (e.g. 270 for the phone camera in fast mode)",
    )
    p.add_argument(
        "--duration", type=float, help="stop after this many seconds of recording"
    )
    p.add_argument(
        "--no-preview", action="store_true", help="record at once, without a window"
    )
    p.add_argument(
        "--operator",
        default=default_operator(),
        help="who records (default %(default)s)",
    )
    p.add_argument("--focal-px", type=float, help="focal length in pixels")
    p.add_argument(
        "--focal-px-long-edge",
        type=int,
        help="long edge (px) of the frame focal-px was measured on",
    )
    p.add_argument(
        "--queue-frames", type=int, default=120, help="writer queue size in frames"
    )
    p.add_argument(
        "--import",
        dest="import_video",
        type=Path,
        metavar="VIDEO",
        help="import a phone video instead of recording from the camera",
    )
    p.add_argument(
        "--mirrored",
        choices=("true", "false"),
        help="with --import: is the video horizontally mirrored (selfie mirroring)?"
        " Left out: unknown (null). Camera recordings are always false.",
    )


def cmd_record(args: argparse.Namespace) -> int:
    try:
        id_kind(args.rec_id)
    except InvalidIdError as exc:
        print(exc)
        return 2
    if (args.focal_px is None) != (args.focal_px_long_edge is None):
        print("--focal-px and --focal-px-long-edge go together")
        return 2
    if args.rotate and args.import_video is not None:
        print("--rotate is for camera recordings; imports use the video's rotation")
        return 2
    if args.mirrored is not None and args.import_video is None:
        print("--mirrored goes with --import; camera recordings are never mirrored")
        return 2

    if args.import_video is not None:
        from isabet.record.importer import import_video

        return import_video(
            args.import_video,
            args.rec_id,
            operator=args.operator,
            mirrored=None if args.mirrored is None else args.mirrored == "true",
            focal_px=args.focal_px,
            focal_px_long_edge=args.focal_px_long_edge,
        )

    from isabet.io.camera import CameraSettings, CameraSource
    from isabet.record.recorder import RecordOptions, has_display, record_camera

    preview = not args.no_preview and has_display()
    if not preview and not args.no_preview:
        print("no display found: recording without preview; stop with Ctrl+C")
    opts = RecordOptions(
        rec_id=args.rec_id,
        device=args.device,
        width=args.width,
        height=args.height,
        fps=args.fps,
        duration_s=args.duration,
        preview=preview,
        operator=args.operator,
        focal_px=args.focal_px,
        focal_px_long_edge=args.focal_px_long_edge,
        queue_frames=args.queue_frames,
        rotate=args.rotate,
    )
    settings = CameraSettings(
        args.device, args.width, args.height, args.fps, rotate=args.rotate
    )
    return record_camera(opts, lambda: CameraSource(settings))
