"""Exercise failures of the evidence gate independently of TLC."""
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import formal_coverage as coverage


class CoverageGateTest(unittest.TestCase):
    def setUp(self):
        self.cases = {
            "baseline": dict(kind="model", properties=["Safety Progress"]),
            "goal": dict(kind="witness"),
            "fault": dict(kind="control", module="Model", expected="Safety"),
        }
        self.controls = {"fault": ["Model", "Safety"]}
        self.register = {"REQ": ["contract", "claim", "baseline.Safety", "goal", "fault", "allow", "reject"]}
        self.tests = {"allow", "reject"}

    def evaluate(self):
        rows, errors = coverage.evaluate(self.register, self.controls, self.cases, self.tests)
        return rows["REQ"]["level"], errors

    def test_complete_chain(self):
        self.assertEqual((4, []), self.evaluate())

    def test_missing_property(self):
        self.cases["baseline"]["properties"] = ["OtherSafety"]
        self.assertTrue(self.evaluate()[1])

    def test_no_model_success_or_mutation_as_witness(self):
        for name in ("fault", "baseline"):
            self.register["REQ"][3] = name
            self.assertEqual(2, self.evaluate()[0])

    def test_surviving_or_missing_control(self):
        self.cases["fault"]["kind"] = "model"
        self.assertTrue(self.evaluate()[1])
        del self.cases["fault"]
        self.assertTrue(self.evaluate()[1])

    def test_misdirected_or_unregistered_fault(self):
        self.cases["fault"]["expected"] = "Other"
        self.assertTrue(self.evaluate()[1])
        self.assertEqual(2, self.evaluate()[0])
        self.controls.clear()
        self.assertTrue(self.evaluate()[1])

    def test_wrong_module_cannot_cover_a_baseline_property(self):
        self.cases["SftpClientStateMachine"] = dict(kind="model", properties=["TypeOK", "Safety"])
        self.assertEqual(["Unregistered baseline property SftpClientStateMachine.Safety"], self.evaluate()[1])

    def test_same_test_cannot_count_for_both_outcomes(self):
        self.register["REQ"][-1] = "allow"
        self.assertEqual(3, self.evaluate()[0])

    def test_lost_kotlin_case(self):
        self.tests.remove("reject")
        self.assertEqual(3, self.evaluate()[0])

    def test_skipped_or_failing_test_does_not_count(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "formalKotlin"
            path.mkdir()
            (path / "TEST-Sample.xml").write_text(
                '<testsuite><testcase classname="Example" name="ok()"/>'
                '<testcase classname="Example" name="skip()"><skipped/></testcase>'
                '<testcase classname="Example" name="fail()"><failure/></testcase></testsuite>')
            with patch.object(coverage, "TEST_RESULTS", path.parent):
                self.assertEqual({"Example.ok"}, coverage.passed_tests())

    def test_empty_duplicate_or_incomplete_register(self):
        for text in ("", "# Only a comment", "a\tb\na\tc", "a\t", "a"):
            with self.assertRaises(ValueError):
                coverage.read_rows(text, 2)

    def test_justification_is_specific_to_a_change(self):
        previous = {"REQ": ["old"]}
        error, = coverage.regressions(previous, {}, {})
        rationale = {error.split("(")[-1].rstrip(")"): "Merged into another critical requirement"}
        self.assertFalse(coverage.regressions(previous, {}, rationale))
        self.assertTrue(coverage.regressions(previous, {"REQ": ["weaker"]}, rationale))
        self.assertFalse(coverage.regressions(previous, {**previous, "NEW": ["new"]}, {}))
