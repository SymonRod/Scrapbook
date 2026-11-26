"""Sliding-window rate limiter kept in memory (per player or per IP address)."""

from __future__ import annotations

import math
import threading
import time
from collections import OrderedDict, deque


class RateLimiter:
    """At most `per_minute` hits per key within `window` seconds.

    Memory is bounded: at most `max_keys` keys are tracked. Idle keys are purged
    as they are found, and when the table is full the least recently used key is
    evicted (which only ever makes the limiter more lenient for that key).
    """

    def __init__(self, per_minute: int, window: float = 60.0, clock=time.monotonic, max_keys: int = 10_000):
        self.per_minute = per_minute
        self.window = window
        self.clock = clock
        self.max_keys = max_keys
        self._hits: OrderedDict[str, deque[float]] = OrderedDict()
        self._lock = threading.Lock()

    def __len__(self) -> int:
        return len(self._hits)

    def hit(self, key: str) -> int:
        """Record an attempt. Returns 0 if allowed, otherwise the seconds to wait
        (value for `Retry-After`)."""
        now = self.clock()
        with self._lock:
            hits = self._hits.get(key)
            if hits is None:
                hits = self._hits[key] = deque()
            else:
                self._hits.move_to_end(key)
            while hits and hits[0] <= now - self.window:
                hits.popleft()
            if len(hits) >= self.per_minute:
                return max(1, math.ceil(hits[0] + self.window - now))
            hits.append(now)
            self._trim(now)
            return 0

    def _trim(self, now: float) -> None:
        if len(self._hits) <= self.max_keys:
            return
        # Oldest-used keys first: drop the idle ones, then evict until under the cap.
        for k in list(self._hits.keys()):
            if len(self._hits) <= self.max_keys // 2:
                break
            v = self._hits[k]
            if not v or v[-1] <= now - self.window:
                del self._hits[k]
        while len(self._hits) > self.max_keys:
            self._hits.popitem(last=False)
