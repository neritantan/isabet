"""Scripted event detector (events/scripted.py)."""

import pytest
from isabet.contracts import Event, FrameMeasures
from isabet.events.scripted import ScriptedEventDetector

FRAMES = [
    {"t_ms": 0, "i": 0, "face": True},
    {"t_ms": 33, "i": 1, "face": True, "events": [{"kind": "SQUEEZE", "t_ms": 33}]},
    {
        "t_ms": 66,
        "i": 2,
        "face": True,
        "events": [
            {"kind": "DROP", "t_ms": 66, "p": 0.9},
            {"kind": "TIP_CONTACT", "t_ms": 66},
        ],
    },
]


def _m(i):
    return FrameMeasures(t_ms=33 * i, i=i, face=True)


def test_replays_events_by_frame():
    det = ScriptedEventDetector(FRAMES)
    assert det.update(_m(0), None, None) == []
    assert det.update(_m(1), None, None) == [Event("SQUEEZE", 33)]
    assert det.update(_m(2), None, None) == [
        Event("DROP", 66, 0.9),
        Event("TIP_CONTACT", 66),
    ]
    assert det.update(_m(2), None, None) == det.update(_m(2), None, None)


def test_unknown_kind_rejected():
    with pytest.raises(ValueError, match="BLINK"):
        ScriptedEventDetector(
            [
                {
                    "t_ms": 0,
                    "i": 0,
                    "face": True,
                    "events": [{"kind": "BLINK", "t_ms": 0}],
                }
            ]
        )
