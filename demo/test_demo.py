import unittest
from run import validate_plan, parse, instant


class PlannerTests(unittest.TestCase):
    def test_valid_edges(self):
        edges = {"policy": [], "measure": [], "decision": ["measure", "policy"]}
        self.assertEqual(validate_plan(edges), edges)

    def test_reject_missing_dependencies_and_untrusted_fields(self):
        for extra in [{"decision": ["policy"]}, {"command": "untrusted"},
                      {"policy": ["decision"]}, {"measure": ["policy"]}]:
            with self.assertRaises(RuntimeError):
                validate_plan(dict({"policy": [], "measure": [],
                                    "decision": ["policy", "measure"]}, **extra))

    def test_json_fence_and_fractional_seconds(self):
        self.assertEqual(parse('```json\n{"x":1}\n```'), {"x": 1})
        self.assertEqual(instant({"timestamp": "2026-01-01T00:00:01.123456789Z"}).microsecond, 123456)
