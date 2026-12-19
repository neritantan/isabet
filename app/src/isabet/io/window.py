"""A preview window (OpenCV HighGUI), only where a display exists."""

from __future__ import annotations

import os

import cv2
import numpy as np

NO_KEY = -1


def has_display() -> bool:
    return bool(os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY"))


class Window:
    """show() draws a frame and returns the key pressed (NO_KEY if none)."""

    def __init__(self, name: str = "isabet") -> None:
        self.name = name
        self._open = False

    def show(self, img: np.ndarray, wait_ms: int = 1) -> int:
        if not self._open:
            cv2.namedWindow(self.name, cv2.WINDOW_AUTOSIZE)
            self._open = True
        cv2.imshow(self.name, img)
        key = cv2.waitKey(wait_ms)
        return NO_KEY if key < 0 else key & 0xFF

    def close(self) -> None:
        if self._open:
            cv2.destroyWindow(self.name)
            cv2.waitKey(1)
            self._open = False
