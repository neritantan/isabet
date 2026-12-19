"""Event detector: interface (contracts.EventDetector) and stand-ins.

B's event rules plug in behind the same interface. Event kinds are listed in
shared/contracts/README.md (SQUEEZE, DROP, TIP_CONTACT).
"""

from isabet.contracts import EventDetector

KINDS = ("SQUEEZE", "DROP", "TIP_CONTACT")

__all__ = ["KINDS", "EventDetector"]
