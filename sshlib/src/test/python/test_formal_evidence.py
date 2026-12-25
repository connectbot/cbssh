"""Checks for stale, incomplete and mismatched publication evidence."""

from copy import deepcopy
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import formal_evidence as evidence
from formal_coverage import PROFILES


class ArchiveEvidence(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.identity = dict(
            revision="a" * 40,
            source="b" * 64,
            run="3",
            version="1.0",
            jars=dict(protocol="0" * 64, sshlib="1" * 64),
        )

    def jar(self, name, path, data=b"class"):
        jar = self.root / (name + "-1.0.jar")
        with ZipFile(jar, "w") as out:
            out.writestr(path, data)
        return str(jar)

    def test_classpath_must_be_unambiguous(self):
        first = self.jar("sshlib", "a.class")
        second = self.jar("protocol", "b.class")
        runtime = os.pathsep.join([first, second])
        self.assertEqual(set(evidence.archives(runtime, "1.0")), {"sshlib", "protocol"})
        duplicate = self.jar("other", "a.class")
        for extra in (duplicate, first, second, "main"):
            with self.assertRaises(ValueError):
                evidence.archives(runtime + os.pathsep + extra, "1.0")
        for bad in ("a.class", "META-INF/versions/17/a.class", "README"):
            self.jar("protocol", bad)
            with self.assertRaises(ValueError):
                evidence.archives(runtime, "1.0")
        for marker in evidence.MARKERS:
            self.jar("protocol", "b.class", marker)
            with self.assertRaises(ValueError):
                evidence.archives(runtime, "1.0")

    def test_identity(self):
        with (
            patch.object(evidence, "source", return_value=self.identity["source"]),
            patch.object(evidence, "revision", return_value=self.identity["revision"]),
            patch.object(evidence, "version", return_value=self.identity["version"]),
        ):
            evidence.validate_inputs(self.identity, "3")
            for field in ("revision", "version", "source", "run"):
                with self.assertRaises(ValueError):
                    evidence.validate_inputs(dict(self.identity, **{field: "wrong"}), "3")
            for field in evidence.MODULES:
                for wrong in ("", "1" * 63, "F" * 64, "G" * 64, "1" * 64 + "\nextra=true", None):
                    changed = deepcopy(self.identity)
                    if wrong is None:
                        del changed["jars"][field]
                    else:
                        changed["jars"][field] = wrong
                    with self.assertRaises(ValueError):
                        evidence.validate_inputs(changed, "3")

    def test_report_identity_and_content(self):
        group = "TlaHostile"
        base = self.root / (evidence.PREFIX + group)
        (name,) = evidence.REPORTS[group]
        file = base / name
        file.parent.mkdir(parents=True)
        file.write_text("checked")
        receipt = base / "receipt.json"
        content = dict(group=group, inputs=self.identity, reports={name: evidence.sha(file)})
        receipt.write_text(json.dumps(content))
        self.assertEqual(evidence.check_bundle(self.root, group, self.identity), content)
        for module in evidence.MODULES:
            other = deepcopy(self.identity)
            other["jars"][module] = "a" * 64
            with self.assertRaises(ValueError):
                evidence.check_bundle(self.root, group, other)
        file.write_text("stale")
        with self.assertRaises(ValueError):
            evidence.check_bundle(self.root, group, self.identity)
        file.unlink()
        with self.assertRaises(ValueError):
            evidence.check_bundle(self.root, group, self.identity)
        receipt.write_text('{"group":1,"group":2}')
        with self.assertRaisesRegex(ValueError, "Duplicate"):
            evidence.check_bundle(self.root, group, self.identity)

    def test_all_decoders_must_agree(self):
        reports = {"Channel": {"reports": {"channel-refinement/Kernel.lean": "a"}}}
        for group in evidence.BYTECODE:
            reports[group] = {"reports": {f"bytecode/{group}/Compiled.lean": "a"}}
        evidence.check_programs(reports)
        for group in reports:
            changed = deepcopy(reports)
            files = changed[group]["reports"]
            files[next(iter(files))] = "b"
            with self.assertRaisesRegex(ValueError, "Different JVM instruction lists"):
                evidence.check_programs(changed)

    def test_missing_suite_or_unexecuted_test(self):
        suite = "formalKotlin"
        source = self.root / "test-results" / suite
        source.mkdir(parents=True)
        test = source / "TEST-p.ExampleTest.xml"
        valid = (
            '<testsuite name="p.ExampleTest" tests="1" skipped="0" failures="0" errors="0">'
            '<testcase classname="p.ExampleTest" name="check()"></testcase></testsuite>'
        )
        test.write_text(valid)

        def reports(minimum=1):
            return list(evidence.test_reports(self.root, suite, {"p.ExampleTest": minimum}))

        self.assertEqual(reports(), [test.relative_to(self.root).as_posix()])
        with self.assertRaises(ValueError):
            reports(minimum=2)
        missing = {"p.ExampleTest": 1, "p.AnotherTest": 1}
        with self.assertRaises(ValueError):
            list(evidence.test_reports(self.root, suite, missing))
        for invalid in (
            valid.replace('tests="1"', 'tests="2"'),
            valid.replace("p.", "q."),
            valid.replace("</testcase>", "<failure/></testcase>"),
            valid.replace("</testcase>", "<skipped/></testcase>"),
            valid.replace("</testcase>", "<system-out>debug</system-out></testcase>"),
            valid.replace("</testsuite>", "<system-err>debug</system-err></testsuite>"),
        ):
            test.write_text(invalid)
            with self.assertRaises(ValueError):
                reports()
        counts = {s: sum(rows.values()) for s, rows in evidence.suite_inventory().items()}
        self.assertGreaterEqual(counts["formalKotlin"], 561)
        self.assertGreaterEqual(counts["recordSshTraces"], 56)

    def test_local_aggregate_requires_the_original_jars(self):
        shards = self.root / "shards"
        shards.mkdir()
        for group in evidence.REPORTS:
            (shards / (evidence.PREFIX + group)).mkdir()
        inputs = self.root / "inputs.json"
        inputs.write_text(json.dumps(self.identity))
        with (
            patch.object(evidence, "SHARDS", shards),
            patch.object(evidence, "ROOT", self.root),
            patch.object(evidence, "INPUT", inputs),
            patch.object(evidence, "validate_inputs"),
            patch.object(evidence, "archives", return_value={"protocol": "1" * 64, "sshlib": "0" * 64}),
        ):
            with self.assertRaisesRegex(ValueError, "Local archives"):
                evidence.aggregate("different")
            (shards / "unrequested").mkdir()
            with self.assertRaisesRegex(ValueError, "unexpected formal shards"):
                evidence.aggregate("different")
            self.assertFalse((self.root / "aggregate/verified.json").exists())

    def test_cannot_seal_stale_report_or_reuse_receipt(self):
        group = "TlaHostile"
        path = self.root / evidence.REPORTS[group][0]
        path.parent.mkdir(parents=True)
        path.write_text("run one")
        inputs = self.root / "inputs.json"
        inputs.write_text(json.dumps(self.identity))
        os.utime(path, (1, 1))
        shards = self.root / "shards"
        with (
            patch.object(evidence, "SHARDS", shards),
            patch.object(evidence, "BUILD", self.root),
            patch.object(evidence, "INPUT", inputs),
            patch.object(evidence, "validate_inputs"),
            patch.object(evidence, "archives", return_value=self.identity["jars"]),
        ):
            with self.assertRaisesRegex(ValueError, "Stale report"):
                evidence.seal(group, "runtime")
            bundle = shards / (evidence.PREFIX + group)
            self.assertFalse((bundle / "receipt.json").exists())
            bundle.rmdir()
            path.write_text("run two")
            evidence.seal(group, "runtime")
            with self.assertRaises(FileExistsError):
                evidence.seal(group, "runtime")
            (bundle / "unrequested").write_text("extra")
            with self.assertRaisesRegex(ValueError, "unexpected evidence"):
                evidence.check_bundle(shards, group, self.identity)

    def test_extended_checks_preserve_reference_bounds_and_controls(self):
        def write(profile, cases):
            (self.root / (profile + ".json")).write_text(json.dumps(cases))

        def case(module):
            return dict(module=module, kind="model", properties=["Safe"], expected=None)

        write("Traces", {"batch": case("Recording")})
        write("Reference", {"reference-1": case("Client")})
        write("Progress", {"SshWriter": case("SshWriter")})
        write("ChannelFlow", {"flow-inbound": case("Flow")})
        write("Comparisons", {"SshComparison": case("Ssh"), "GlobalComparison": case("Global")})
        options = dict(
            AdversaryOwnsHostKey="FALSE", EnableHostileEnvironment="FALSE", EnforceKexProofVerification="TRUE"
        )
        cases = {
            "flow-duplex": ("Flow", dict(Stall="FALSE", MaxInputs="2", Direction='"Duplex"')),
            "flow-inbound-4": ("Flow", dict(Stall="FALSE", MaxInputs="4", Direction='"Inbound"')),
            "reference-2": ("Client", dict(options, MaxChannels="2")),
            "SshComparison": ("Ssh", dict(options, MaxChannels="2")),
            "SshComparisonFull": ("Ssh", dict(options, MaxChannels="1")),
            "GlobalComparison": ("Global", dict(Capacity="3", AllowFailure="TRUE", StallReply="FALSE")),
            "SshWriter": ("SshWriter", dict(Capacity="3", AllowFailure="TRUE", StallWriter="FALSE")),
            "batch": ("Recording", dict(Scenario='"batch"')),
            "overlap": ("Recording", dict(Scenario='"overlap"')),
        }
        extended = {
            name: dict(
                case(module), constants=constants, view=["ComparisonView"] if name == "SshComparison" else []
            )
            for name, (module, constants) in cases.items()
        }
        write("Extended", extended)
        evidence.check_extended(self.root)
        for name in extended:
            for key in (*extended[name]["constants"], "unreviewed"):
                reduced = deepcopy(extended)
                reduced[name]["constants"][key] = "changed"
                write("Extended", reduced)
                with self.subTest(name=name, key=key), self.assertRaisesRegex(ValueError, "Changed extended"):
                    evidence.check_extended(self.root)
        del extended["SshComparisonFull"]
        write("Extended", extended)
        with self.assertRaisesRegex(ValueError, "Missing"):
            evidence.check_extended(self.root)

    def test_tla_reports_partition(self):
        profiles = [
            p.removesuffix(".json") for reports in evidence.TLA.values() for p in reports if p.endswith(".json")
        ]
        self.assertCountEqual(profiles, [*PROFILES, "Extended"])
        reports = [path for paths in evidence.REPORTS.values() for path in paths]
        self.assertEqual(len(reports), len(set(reports)))


if __name__ == "__main__":
    unittest.main()
