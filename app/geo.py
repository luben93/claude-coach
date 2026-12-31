"""The GPS track of a recording as distance and speed over time."""
from __future__ import annotations

import math

from .recording import Recording

MAX_ACCURACY = 30          # metres; worse fixes jump around


def track(rec: Recording) -> list[tuple[float, float, float]]:
    """(epoch seconds, metres so far, m/s) for every usable fix."""
    out: list[tuple[float, float, float]] = []
    metres, last = 0.0, None
    for t, lat, lon, _, speed, accuracy in sorted(rec.gps):
        if not 0 <= accuracy <= MAX_ACCURACY:
            continue
        if any(a <= t < b for a, b in rec.pauses):
            last = None                         # don't connect across a pause
            continue
        if last:
            dy = (lat - last[1]) * 111_195
            dx = (lon - last[2]) * 111_195 * math.cos(math.radians(lat))
            step = math.hypot(dx, dy)
            if speed < 0:                       # no doppler speed: from the fixes
                speed = step / max(t - last[0], 1)
            metres += step
        out.append((t, metres, max(speed, 0.0)))
        last = (t, lat, lon)
    return out
