"""Drawing landmarks and measures on a frame (annotated video, check images)."""

from __future__ import annotations

import cv2
import numpy as np

from isabet.contracts import FrameMeasures
from isabet.measures import landmarks as lm

_FONT = cv2.FONT_HERSHEY_SIMPLEX
_GREEN = (0, 255, 0)
_YELLOW = (0, 255, 255)
_MAGENTA = (255, 0, 255)
_WHITE = (255, 255, 255)
_BLACK = (0, 0, 0)


def _fmt(v: float | None, spec: str) -> str:
    return "-" if v is None else format(v, spec)


def _text(img, text, org, scale, color=_WHITE) -> None:
    th = max(1, round(2 * scale))
    cv2.putText(img, text, org, _FONT, scale, _BLACK, th + 2, cv2.LINE_AA)
    cv2.putText(img, text, org, _FONT, scale, color, th, cv2.LINE_AA)


def measure_lines(m: FrameMeasures, f_source: str = "none") -> list[str]:
    dist = _fmt(m.dist_mm, ".0f") + " mm"
    if m.dist_mm is not None and f_source == "assumed":
        dist += " (f assumed, unvalidated)"
    return [
        f"frame {m.i}  t {m.t_ms} ms  face {'yes' if m.face else 'no'}",
        f"EAR L {_fmt(m.ear_l, '.3f')}  R {_fmt(m.ear_r, '.3f')}",
        f"blink L {_fmt(m.blink_score_l, '.2f')}  R {_fmt(m.blink_score_r, '.2f')}",
        (
            f"pitch {_fmt(m.pitch_deg, '+.1f')}  yaw {_fmt(m.yaw_deg, '+.1f')}"
            f"  roll {_fmt(m.roll_deg, '+.1f')} deg"
        ),
        f"iris {_fmt(m.iris_px, '.1f')} px  dist {dist}",
    ]


def annotate(
    img: np.ndarray,
    points: np.ndarray | None,
    m: FrameMeasures,
    *,
    f_source: str = "none",
    numbers: bool = False,
) -> np.ndarray:
    """Draws on a copy of `img`. `points` (478, >=2) must be in `img` pixels."""
    out = img.copy()
    s = out.shape[1] / 1080  # text and marks scale with the image width
    if points is not None:
        p = np.asarray(points, dtype=np.float64)[:, :2]
        for side, ear_idx, boundary, centre in (
            ("L", lm.LEFT_EYE_EAR, lm.LEFT_IRIS_BOUNDARY, lm.LEFT_IRIS_CENTER),
            ("R", lm.RIGHT_EYE_EAR, lm.RIGHT_IRIS_BOUNDARY, lm.RIGHT_IRIS_CENTER),
        ):
            for n, k in enumerate(ear_idx):
                xy = tuple(round(v) for v in p[k])
                cv2.circle(out, xy, max(2, round(3 * s)), _GREEN, -1, cv2.LINE_AA)
                if numbers:
                    off = (round(4 * s), round((-6 if n in (1, 2) else 16) * s))
                    _text(
                        out, str(k), (xy[0] + off[0], xy[1] + off[1]), 0.35 * s, _GREEN
                    )
            c = p[centre]
            r = float(np.mean(np.linalg.norm(p[list(boundary)] - c, axis=1)))
            cxy = tuple(round(v) for v in c)
            cv2.circle(
                out, cxy, max(1, round(r)), _YELLOW, max(1, round(s)), cv2.LINE_AA
            )
            cv2.circle(out, cxy, max(1, round(2 * s)), _MAGENTA, -1, cv2.LINE_AA)
            top = round(p[list(ear_idx)][:, 1].min() - 30 * s)
            _text(out, side, (cxy[0] - round(8 * s), top), 0.9 * s, _MAGENTA)
    y = round(40 * s)
    for line in measure_lines(m, f_source):
        _text(out, line, (round(12 * s), y), 0.8 * s)
        y += round(36 * s)
    return out


# ---- guidance overlay: state, the alert being spoken, eye and tip marks ----

_ORANGE = (0, 165, 255)
_ASCII = str.maketrans("çğıöşüÇĞİÖŞÜ", "cgiosuCGIOSU")


def _ttf(size: int):
    """DejaVu Sans (ships with matplotlib, a mediapipe dependency) at `size`
    px, or None: then text is drawn with OpenCV, Turkish letters folded to
    ASCII."""
    try:
        import matplotlib
        from PIL import ImageFont

        path = f"{matplotlib.get_data_path()}/fonts/ttf/DejaVuSans-Bold.ttf"
        return ImageFont.truetype(path, size)
    except (ImportError, OSError):
        return None


def wrap(text: str, max_chars: int) -> list[str]:
    lines, line = [], ""
    for word in text.split():
        if line and len(line) + 1 + len(word) > max_chars:
            lines.append(line)
            line = word
        else:
            line = f"{line} {word}".strip()
    return [*lines, line] if line else lines


def put_lines(img: np.ndarray, lines: list[str], top_left, size_px: int, color):
    """Draws `lines` in place, with an outline; Unicode when a font is found."""
    x, y = top_left
    font = _ttf(size_px)
    if font is None:
        for line in lines:
            y += size_px
            _text(img, line.translate(_ASCII), (x, y), size_px / 30, color)
            y += size_px // 3
        return
    from PIL import Image, ImageDraw

    pil = Image.fromarray(img[:, :, ::-1])
    d = ImageDraw.Draw(pil)
    rgb = tuple(reversed(color))
    for line in lines:
        d.text((x, y), line, font=font, fill=rgb, stroke_width=2, stroke_fill=(0, 0, 0))
        y += round(size_px * 1.3)
    img[:] = np.asarray(pil)[:, :, ::-1]


def draw_guidance(
    img: np.ndarray,
    *,
    state: str,
    eyes=(),
    tip=None,
    conditions=(),
    alert_text: str | None = None,
    scale: float = 1.0,
) -> np.ndarray:
    """Draws in place and returns `img`. Positions (`eyes`: Points, `tip`: a
    Box) are in source-frame pixels, multiplied by `scale` to `img` pixels.

    The state and the waiting conditions at the top right, the text of the
    alert being spoken in a band at the bottom, eye centres and the tip box.
    """
    h, w = img.shape[:2]
    s = w / 1080

    def pt(x, y):
        return round(x * scale), round(y * scale)

    for c in eyes:
        if c is not None:
            cv2.circle(
                img, pt(c.x, c.y), max(3, round(8 * s)), _MAGENTA, 2, cv2.LINE_AA
            )
    if tip is not None:
        cv2.rectangle(
            img,
            pt(tip.x1, tip.y1),
            pt(tip.x2, tip.y2),
            _ORANGE,
            max(2, round(4 * s)),
            cv2.LINE_AA,
        )
        put_lines(
            img, ["uç"], pt(tip.x1, tip.y1 - 40 * s / scale), round(26 * s), _ORANGE
        )
    top = [state, *conditions]
    put_lines(img, top[:1], (round(w - 420 * s), round(20 * s)), round(40 * s), _YELLOW)
    put_lines(img, top[1:], (round(w - 420 * s), round(75 * s)), round(26 * s), _ORANGE)
    if alert_text:
        lines = wrap(alert_text, 34)
        size = round(44 * s)
        band = round(len(lines) * size * 1.3 + 30 * s)
        overlay = img.copy()
        cv2.rectangle(overlay, (0, h - band), (w, h), _BLACK, -1)
        cv2.addWeighted(overlay, 0.55, img, 0.45, 0, dst=img)
        put_lines(img, lines, (round(20 * s), h - band + round(15 * s)), size, _WHITE)
    return img
