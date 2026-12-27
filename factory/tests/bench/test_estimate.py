import json
import tempfile
import unittest
from pathlib import Path

from cycletime_factory.bench import estimate


class GuardTest(unittest.TestCase):
    def test_nothing_starts_over_or_without_a_written_limit(self):
        started = []
        with tempfile.TemporaryDirectory() as tmp:
            limit = Path(tmp) / "limit.json"
            run = lambda **kw: estimate.run_batch(["a", "b"], lambda i: started.append(i) or {"item": i},
                                                  concurrency=2, limit_file=limit, **kw)
            with self.assertRaises(estimate.OverLimit):
                run(budget_usd=1)
            limit.write_text(json.dumps({"limit_usd": 10}))
            with self.assertRaises(estimate.OverLimit):
                run(budget_usd=6)
            with self.assertRaises(estimate.OverLimit):
                run(budget_usd=4, spent_usd=3)
            self.assertEqual(started, [])
            self.assertEqual(len(run(budget_usd=5)), 2)

    def test_one_broken_item_does_not_lose_the_batch(self):
        with tempfile.TemporaryDirectory() as tmp:
            limit = Path(tmp) / "limit.json"
            limit.write_text('{"limit_usd": 10}')
            rows = estimate.run_batch([1, 0], lambda i: {"v": 1 // i}, budget_usd=1, concurrency=2, limit_file=limit)
        self.assertEqual(rows[0], {"v": 1})
        self.assertTrue(rows[1]["infra_error"])

    def test_estimate(self):
        e = estimate.estimate(100, 20, 50, arms=2, minutes_per_item=60)
        self.assertEqual((e.cost_usd, e.hours, e.ram_gb), (4000, 4.0, 400))


class StatisticsTest(unittest.TestCase):
    def test_known_values(self):
        low, high = estimate.wilson(60, 100)
        self.assertAlmostEqual(low, 0.502, places=3)
        self.assertAlmostEqual(high, 0.691, places=3)
        self.assertAlmostEqual(estimate.mcnemar_exact(1, 9), 0.021484, places=6)
        self.assertEqual(estimate.mcnemar_exact(0, 0), 1.0)

    def test_paired_needs_the_same_items(self):
        a, b = {"x": True, "y": True, "z": False}, {"x": True, "y": False, "z": False}
        result = estimate.paired(a, b)
        self.assertEqual((result["only_a"], result["only_b"], result["n"]), (1, 0, 3))
        with self.assertRaises(ValueError):
            estimate.paired(a, {"x": True})

    def test_power_grows_with_the_sample_and_the_gap(self):
        self.assertLess(estimate.power_above(50, 0.7), estimate.power_above(200, 0.7))
        self.assertLess(estimate.power_above(200, 0.6), 0.06)  # at the threshold: only the error rate
        self.assertLess(estimate.power_paired(100, 0.6, 0.5, 0.5), estimate.power_paired(100, 0.6, 0.5, 0.2))


if __name__ == "__main__":
    unittest.main()
