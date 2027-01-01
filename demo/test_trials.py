import ast
import tempfile
import unittest
from pathlib import Path

from dag_trials import graph, fit, BLOCKS
from paired import node, correct, CASES, AGENTS
from summarize_trials import compare


class TrialTests(unittest.TestCase):
    def test_fixtures_and_nonexecuting_oracle(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for i, (_, bug, _, repair) in enumerate(CASES):
                node(i, root)
                ast.parse((root / "bug.py").read_text())
                self.assertFalse(correct(i, bug))
                self.assertTrue(correct(i, "return " + repair))
                self.assertFalse(correct(i, 'print("not a solution")'))

    def test_no_holdout_leakage(self):
        rows = [dict(index=i, agent=a, split="train", state="COMPLETED", ms=100+i)
                for i in range(4) for a in AGENTS]
        baseline = fit(rows)
        rows.append(dict(index=5, agent=AGENTS[0], split="test", state="COMPLETED", ms=999999))
        self.assertEqual(fit(rows), baseline)
        with self.assertRaises(ValueError):
            fit(rows[1:])

    def test_identical_files_for_dependent_pair(self):
        for block in range(len(BLOCKS)):
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                nodes = graph(root, block, {})
                self.assertEqual(nodes[-1]["dependsOn"], ["seed"])
                self.assertEqual(nodes[-1]["metadata"]["workingDirectory"], "shared")
                source = ast.parse((root / "shared" / "bug.py").read_text())
                self.assertEqual([f.name for f in source.body], [CASES[i][0] for i in BLOCKS[block][2:]])

    def test_missing_trials_rejected(self):
        with self.assertRaises(ValueError):
            compare([])
