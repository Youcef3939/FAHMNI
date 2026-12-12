import time
from collections import deque
from typing import Callable


class RateLimiter:
    """Sliding-window limiter keyed by client IP, held in memory."""

    def __init__(
        self,
        limit: int,
        window_s: float = 60.0,
        max_clients: int = 10_000,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self.limit = limit
        self.window_s = window_s
        self.max_clients = max_clients
        self._clock = clock
        self._hits: dict[str, deque[float]] = {}

    def check(self, client: str) -> float | None:
        """Record a request. Return None if allowed, else seconds until a slot frees up."""
        now = self._clock()
        cutoff = now - self.window_s
        if client not in self._hits and len(self._hits) >= self.max_clients:
            self._sweep(cutoff)
        hits = self._hits.setdefault(client, deque())
        while hits and hits[0] <= cutoff:
            hits.popleft()
        if len(hits) >= self.limit:
            return max(1.0, hits[0] + self.window_s - now)
        hits.append(now)
        return None

    def _sweep(self, cutoff: float) -> None:
        for client in [c for c, hits in self._hits.items() if not hits or hits[-1] <= cutoff]:
            del self._hits[client]


class ConcurrencyGate:
    """Non-blocking cap on simultaneous requests (single event loop, so no lock)."""

    def __init__(self, limit: int) -> None:
        self.limit = limit
        self.active = 0

    def try_acquire(self) -> bool:
        if self.active >= self.limit:
            return False
        self.active += 1
        return True

    def release(self) -> None:
        self.active = max(0, self.active - 1)
