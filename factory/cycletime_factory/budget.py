"""Hard spending limit: money is reserved before an agent starts and settled when it ends."""
from __future__ import annotations

import itertools
import math
import threading
from dataclasses import dataclass


@dataclass(frozen=True)
class Reservation:
    id: int
    usd: float


class Ledger:
    """Spent + reserved never exceeds the limit. An agent that overshoots is charged its true cost."""

    def __init__(self, limit_usd: float):
        if not math.isfinite(limit_usd) or limit_usd < 0:
            raise ValueError("budget must be a non-negative number")
        self.limit = float(limit_usd)
        self._spent = 0.0
        self._held: dict[int, float] = {}
        self._ids = itertools.count(1)
        self._changed = threading.Condition()

    @property
    def spent(self) -> float:
        with self._changed:
            return self._spent

    @property
    def reserved(self) -> float:
        with self._changed:
            return sum(self._held.values())

    @property
    def available(self) -> float:
        with self._changed:
            return self._available()

    def _available(self) -> float:
        return max(0.0, self.limit - self._spent - sum(self._held.values()))

    def reserve(self, usd: float) -> Reservation | None:
        with self._changed:
            if not usd > 0 or usd > self._available() + 1e-9:
                return None
            res = Reservation(next(self._ids), float(usd))
            self._held[res.id] = res.usd
            return res

    def reserve_up_to(self, want: float, minimum: float) -> Reservation | None:
        """Reserve as much of `want` as is free now, but not less than `minimum`."""
        with self._changed:
            usd = min(want, self._available())
            return self.reserve(usd) if usd >= minimum else None

    def settle(self, reservation: Reservation, actual_usd: float) -> None:
        with self._changed:
            if self._held.pop(reservation.id, None) is None:
                raise ValueError("reservation already settled")
            cost = actual_usd if math.isfinite(actual_usd) else reservation.usd
            self._spent += max(0.0, cost)
            self._changed.notify_all()
