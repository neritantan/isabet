# Ownership note: file mode

Agreed between Enes (P1) and Sadık (P2), recorded here per AGENTS.md rule 8.

The ownership table in docs/plan.md §7 gives `app/src/isabet/io/` to P1. For the
file-mode (headless) path we agreed on an exception:

| Part | Owner |
| --- | --- |
| `io/` video file source (`--source file`) | P2 (Sadık) |
| `io/` video writer (`--out-video`, annotated video) | P2 (Sadık) |
| File-mode loop in `pipeline.py` | P2 (Sadık) |
| `isabet run` subcommand in `cli.py` | P2 (Sadık) |
| `io/camera.py`, `record/`, audio output | P1 (Enes), unchanged |

Live wiring (`--source camera`, `--show`, `--audio speaker`) stays with P1 and plugs into the
same pipeline through the `FrameSource` / `AudioSink` protocols in `contracts.py`.
