"""Negative controls for incomplete or misleading evidence."""

import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from mutations import controls, table
from vectors import inputs
from verify import (
    GROUPS,
    INTERPRETER,
    audit,
    audit_reports,
    compare,
    configured_lean_version,
    control_groups,
    inventory,
    require_observations,
    write_observations,
)


class GateTest(unittest.TestCase):
    def test_partition_and_witness_inventory(self):
        methods = table("methods", 5)
        families = [f for group in GROUPS.values() for f in group]
        self.assertEqual(len(set(families)), len(families))
        self.assertEqual(set(families), {r[0] for r in methods})
        self.assertEqual(len({row[1] for row in methods}), 42)
        self.assertEqual(len(methods), 42)
        self.assertEqual({row[1] for row in methods}, {r[0] for r in table("callers", 3)})
        self.assertEqual(len(table("faults", 4)), 42)
        for group, slices in GROUPS.items():
            rows = inputs(slices)
            self.assertEqual(len(rows), {"Data": 197, "Ownership": 215, "Transport": 307}[group])
            self.assertIn(INTERPRETER[group][2], rows)
            _, witnesses = controls(slices)
            self.assertEqual(set(witnesses), {row[1] for row in methods if row[0] in slices})
            self.assertEqual(set(witnesses), {row.split()[0] for row in rows})
            modules, strict, names = inventory(slices)
            self.assertTrue(strict < names)
            self.assertTrue({"simulate", "sameHistories"} <= strict)
            self.assertTrue(set(slices) <= set(modules))
            if group == "Data":
                self.assertTrue({"Sftp.noReuse", "Sftp.exactBudget"} <= names)
            if group == "Ownership":
                self.assertIn("Global.fifo", names)

    def test_axiom_allowlist(self):
        raw = "'VM.Raw' does not depend on any axioms"
        math = "'VM.Math' depends on axioms: [propext, Quot.sound]"
        good = raw + "\n" + math
        audit(good, {"Raw", "Math"}, {"Raw"})
        for bad in (
            math,
            raw,
            good + "\n" + raw,
            good + "\nwarning",
            good.replace("Quot.sound", "sorryAx"),
            good.replace("propext", "Classical.choice"),
            good.replace(raw, "'VM.Raw' depends on axioms: [propext]"),
        ):
            with self.assertRaises(ValueError):
                audit(bad, {"Raw", "Math"}, {"Raw"})

    def test_downloaded_proof_requires_complete_and_divergent_evidence(self):
        scratch = TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        root = Path(scratch.name)
        group, digest = "Transport", "a" * 64
        slices = GROUPS[group]
        rows = inputs(slices)
        _, witnesses = controls(slices)
        _, _, judgments = inventory(slices)
        judgments.update("detects_" + name for name in witnesses)
        _, _, row, divergence = INTERPRETER[group]
        (root / "results.json").write_text(
            json.dumps(
                dict(
                    group=group,
                    slices=slices,
                    lean=configured_lean_version(),
                    jar=digest,
                    methods=sorted(witnesses),
                    judgments=sorted(judgments),
                    controls=witnesses,
                    observations=len(rows),
                    interpreter=row,
                )
            )
        )
        (root / "axioms.txt").write_text(
            "".join(f"'VM.{name}' does not depend on any axioms\n" for name in sorted(judgments))
        )
        clean = {v: ("ok", "", "") for v in rows}
        bad = {v: ("wrong", "", "") for batch in control_groups(witnesses).values() for v in batch}
        for observer in ("lean", "jvm"):
            write_observations(root / f"Compiled-{observer}.tsv", clean)
            write_observations(root / f"Faulty-{observer}.tsv", bad)
        write_observations(root / "wrong-interpreter.tsv", {row: divergence})
        audit_reports(root, group, digest)
        with self.assertRaisesRegex(ValueError, "inventory"):
            audit_reports(root, group, "b" * 64)
        report = root / "results.json"
        original = report.read_text()
        report.write_text(json.dumps({**json.loads(original), "lean": "0.0.0"}))
        with self.assertRaisesRegex(ValueError, "inventory"):
            audit_reports(root, group, digest)
        report.write_text(original)
        for name in ("axioms.txt", "Compiled-lean.tsv", "Faulty-jvm.tsv", "wrong-interpreter.tsv"):
            file = root / name
            contents = file.read_text()
            file.write_text(contents.partition("\n")[2])
            with self.subTest(name=name), self.assertRaises(ValueError):
                audit_reports(root, group, digest)
            file.write_text(contents)
        first = next(iter(bad))
        bad[first] = clean[first]
        for observer in ("lean", "jvm"):
            write_observations(root / f"Faulty-{observer}.tsv", bad)
        with self.assertRaisesRegex(ValueError, "Silent compiled"):
            audit_reports(root, group, digest)

    def test_observations_fail_closed(self):
        rows = ["a 1", "b 0"]
        first, last = "a 1\tok\t\tready\n", "b 0\tssh\tstate\t\n"
        expected = require_observations(rows, first + last)
        for bad in (
            last,
            first,
            first + first,
            last + first,
            first + last + last,
            first.replace("ok", "BAD") + last,
            first.replace("ok", "") + last,
        ):
            with self.assertRaises(ValueError):
                require_observations(rows, bad)
        for text in (first.replace("ready", "") + last, first + last.replace("ssh", "ok")):
            with self.assertRaises(ValueError):
                compare(require_observations(rows, text), expected)


if __name__ == "__main__":
    unittest.main()
