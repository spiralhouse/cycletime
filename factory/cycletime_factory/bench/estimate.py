"""Cost, time and machine estimates, the spending guard, and the statistics for the final report.

    python3 -m cycletime_factory.bench.estimate            # sample-size and cost tables
"""
from __future__ import annotations

import json
import math
from concurrent.futures import ThreadPoolExecutor
from dataclasses import asdict, dataclass
from functools import lru_cache
from pathlib import Path
from typing import Any, Callable


class OverLimit(RuntimeError):
    pass


@dataclass(frozen=True)
class Estimate:
    items: int
    arms: int
    budget_usd: float      # hard cap per item and arm
    cost_usd: float        # worst case: every item spends its cap
    hours: float
    disk_gb: float
    ram_gb: float
    cpus: float


def estimate(items: int, budget_usd: float, concurrency: int, *, arms: int = 1, minutes_per_item: float = 120,
             ram_gb_per_item: float = 8, cpus_per_item: float = 4, base_image_gb: float = 4.2,
             extra_gb_per_item: float = 1.0) -> Estimate:
    """Everything except cost rests on the per-item figures passed in; they are assumptions until measured."""
    if items < 0 or budget_usd < 0 or concurrency < 1 or arms < 1:
        raise ValueError("items and budget must be >= 0, concurrency and arms >= 1")
    live = min(concurrency, items * arms)
    return Estimate(items, arms, budget_usd, items * arms * budget_usd,
                    math.ceil(items * arms / concurrency) * minutes_per_item / 60,
                    base_image_gb + items * extra_gb_per_item, live * ram_gb_per_item, live * cpus_per_item)


def check_limit(cost_usd: float, limit_file: Path) -> float:
    """Refuse unless a written limit exists and covers the worst case. Returns the limit."""
    try:
        limit = float(json.loads(limit_file.read_text())["limit_usd"])
    except (OSError, ValueError, KeyError, TypeError) as exc:
        raise OverLimit(f'no written spending limit: {limit_file} must hold {{"limit_usd": N}} ({exc})') from exc
    if not (math.isfinite(limit) and cost_usd <= limit):
        raise OverLimit(f"worst case ${cost_usd:,.2f} is over the written limit ${limit:,.2f}; nothing was started")
    return limit


def run_batch(items: list, run_one: Callable[[Any], dict], *, budget_usd: float, concurrency: int,
              limit_file: Path, spent_usd: float = 0.0) -> list[dict]:
    """Check the limit, then run. `spent_usd` is what earlier batches used of the same limit."""
    check_limit(spent_usd + estimate(len(items), budget_usd, concurrency).cost_usd, limit_file)

    def guarded(item) -> dict:
        try:
            return run_one(item)
        except Exception as exc:  # one broken item must not lose the rest of a paid batch
            return {"item": item, "error": f"{type(exc).__name__}: {exc}", "infra_error": True}

    with ThreadPoolExecutor(max_workers=concurrency) as pool:
        return list(pool.map(guarded, items))


# Statistics ----------------------------------------------------------------------------------

def wilson(successes: int, n: int, z: float = 1.959964) -> tuple[float, float]:
    if n == 0:
        return 0.0, 1.0
    p = successes / n
    denom = 1 + z * z / n
    mid = (p + z * z / (2 * n)) / denom
    half = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / denom
    return max(0.0, mid - half), min(1.0, mid + half)


def _pmf(k: int, n: int, p: float) -> float:
    if p <= 0 or p >= 1:
        return float(k == (0 if p <= 0 else n))
    return math.exp(math.lgamma(n + 1) - math.lgamma(k + 1) - math.lgamma(n - k + 1)
                    + k * math.log(p) + (n - k) * math.log1p(-p))


def _upper(k: int, n: int, p: float) -> float:
    """P(X >= k)."""
    return min(1.0, sum(_pmf(i, n, p) for i in range(k, n + 1)))


def mcnemar_exact(only_a: int, only_b: int) -> float:
    """Two-sided exact p-value from the two discordant counts."""
    n = only_a + only_b
    return 1.0 if n == 0 else min(1.0, 2 * _upper(max(only_a, only_b), n, 0.5))


def paired(a: dict[str, bool], b: dict[str, bool]) -> dict:
    """Compare two arms item by item. Both must have run exactly the same items."""
    if set(a) != set(b):
        raise ValueError("the two arms did not run the same items")
    n = len(a)
    only_a = sum(a[i] and not b[i] for i in a)
    only_b = sum(b[i] and not a[i] for i in a)
    k_a, k_b = sum(a.values()), sum(b.values())
    return {"n": n, "solved_a": k_a, "solved_b": k_b, "rate_a": k_a / n if n else 0.0,
            "rate_b": k_b / n if n else 0.0, "ci_a": wilson(k_a, n), "ci_b": wilson(k_b, n),
            "only_a": only_a, "only_b": only_b, "p_mcnemar": mcnemar_exact(only_a, only_b)}


@lru_cache(maxsize=None)
def _critical(n: int, alpha: float, p0: float) -> int:
    """Smallest k with P(X >= k | n, p0) <= alpha (n + 1 if none)."""
    tail = 0.0
    for k in range(n, -1, -1):
        tail += _pmf(k, n, p0)
        if tail > alpha:
            return k + 1
    return 0


def power_above(n: int, true_rate: float, threshold: float = 0.60, alpha: float = 0.05) -> float:
    """Chance that an exact one-sided test shows the rate is above the threshold."""
    k = _critical(n, alpha, threshold)
    return _upper(k, n, true_rate) if k <= n else 0.0


def power_paired(n: int, p_team: float, p_solo: float, discordance: float, alpha: float = 0.05) -> float:
    """Chance that McNemar's exact test (two-sided) finds team > solo.

    `discordance` is the share of items exactly one arm solves. It is at least the gap between
    the rates, and p_team + p_solo - 2 * p_team * p_solo if the arms were independent.
    """
    win = (discordance + p_team - p_solo) / 2
    if not 0 <= discordance - win <= discordance <= 1:
        raise ValueError("discordance is inconsistent with the two rates")
    total = 0.0
    for d in range(1, n + 1):
        weight = _pmf(d, n, discordance)
        if weight > 1e-12:
            k = _critical(d, alpha / 2, 0.5)
            if k <= d:
                total += weight * _upper(k, d, win / discordance)
    return total


def smallest_n(power: Callable[[int], float], target: float = 0.8, step: int = 5, maximum: int = 5000) -> int | None:
    """First n, in steps of `step`, that reaches the target power."""
    return next((n for n in range(step, maximum + 1, step) if power(n) >= target), None)


def tables() -> str:
    lines = ["Items needed to show the solve rate is above 60% (exact one-sided test, alpha 0.05, power 0.8)"]
    for rate in (0.65, 0.70, 0.75, 0.80):
        lines.append(f"  true rate {rate:.0%}: {smallest_n(lambda n: power_above(n, rate))}")
    lines.append("Pairs needed to show team > solo, true rates 60% vs 50% (McNemar exact, alpha 0.05, power 0.8)")
    for label, discordance in (("arms independent", 0.50), ("moderately correlated", 0.30),
                               ("strongly correlated", 0.20), ("team never loses", 0.10)):
        lines.append(f"  discordant {discordance:.0%} ({label}): "
                     f"{smallest_n(lambda n: power_paired(n, 0.6, 0.5, discordance))}")
    lines.append("Worst-case cost, both arms (USD)")
    lines.append("  items   $5/item  $20/item  $50/item  $100/item")
    for items in (20, 50, 100, 200, 400):
        costs = [estimate(items, b, 50, arms=2).cost_usd for b in (5, 20, 50, 100)]
        lines.append(f"  {items:>5}" + "".join(f"{c:>10,.0f}" for c in costs))
    lines.append("Machine for 50 items at once (assumed per item: 8 GB, 4 CPUs, 120 min, 1 GB disk)")
    lines.append(f"  {asdict(estimate(200, 20, 50, arms=2))}")
    return "\n".join(lines)


if __name__ == "__main__":
    print(tables())
