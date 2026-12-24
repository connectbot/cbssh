"""Regression checks for the schedule denominator, replay protocol and L4+ gate."""
import json
import tempfile
import unittest
from pathlib import Path

import correspondence as replay
import correspondence_coverage as gate
from kotlin_refinement import replace
from formal_coverage import read_rows


def printed(record):
    return json.dumps(json.dumps(record)) + "\n"


class DenominatorTest(unittest.TestCase):
    def test_every_linear_extension_and_input_partition(self):
        specs, expected = replay.plans("Race\tInit|Resume\tA,B,C\tA<C\tStop|Close\n")
        self.assertEqual(4, len(specs))
        self.assertEqual(12, len(expected))
        self.assertIn(("Race", ("Init", "B", "A", "C", "Stop")), expected)
        self.assertNotIn(("Race", ("Resume", "C", "A", "B", "Close")), expected)

    def test_missing_duplicate_and_unexpected_schedule(self):
        a = printed(["Schedule", "Race", [["A", True, ["s"], []], ["B", True, ["s"], []]]])
        for output in (a, a + a, a.replace("Race", "Other")):
            with self.subTest(output=output), self.assertRaises(ValueError):
                list(replay.programs(lambda *args, **kw: output, "Race\t-\tA,B\t-\t-"))

    def test_ambiguous_or_impossible_plan(self):
        for race, constraints in (("A,A", "-"), ("A,B", "A<B,B<A"), ("A", "A<B"), ("-", "-")):
            with self.subTest(race=race), self.assertRaises(ValueError):
                replay.plans(f"Race\t-\t{race}\t{constraints}\t-")

    def test_menu_covers_back_edges_and_refusals(self):
        initial = printed(["Menu", "M", True, "idle", [
            ["Submit", "busy", True, ["busy"], ["sent"]], ["Reply", "idle", False, ["idle"], []]]])
        busy = printed(["Menu", "M", False, "busy", [
            ["Reply", "idle", True, ["idle"], ["done"]], ["Submit", "busy", False, ["busy"], []]]])
        item = replay.inventory(list(replay.menus(busy + initial)))["M"]
        self.assertEqual((4, 4, 2, 2, 2, 2, 0), tuple(item[key] for key in gate.COUNTS))
        with self.assertRaises(ValueError):
            list(replay.menus(initial + initial))

    def test_unreachable_menu_or_duplicate_command(self):
        command = ["A", "idle", True, ["idle"], []]
        for steps in ([command, command], [command]):
            with self.assertRaises(ValueError):
                list(replay.menus(printed(["Menu", "M", True, "idle", steps]) +
                                  printed(["Menu", "M", False, "orphan", [command]])))

    def test_missing_continuation_even_when_the_declared_plan_was_replayed(self):
        ready = replay.Step("Ready", True, "A+B,active", ())
        end = replay.Step("Stop", True, "-,closed", ())
        left = replay.Trial("SftpTasks", (ready, replay.Step("A", True, "-,active", ()), end), True)
        right = replay.Trial("SftpTasks", (ready, replay.Step("B", True, "-,active", ()), end), True)
        self.assertEqual(2, replay.inventory([left, right])["SftpTasks"]["choices"])
        with self.assertRaisesRegex(ValueError, "Runnable choices"):
            replay.inventory([left])

    def test_exact_initial_leaf_and_concrete_kotlin_transition(self):
        output = printed(["Menu", "M", True, "idle", []])
        declared = {"M/@Init": ["idle"], "M/idle.A": ["A"]}
        replay.check_transitions(output, declared, declared)
        with self.assertRaisesRegex(ValueError, "startup"):
            replay.check_transitions(output, {"M/@Init": ["closed"]}, declared)
        with self.assertRaisesRegex(ValueError, "transition"):
            replay.check_transitions(output, {"M/@Init": ["idle"]}, declared)

    def test_shared_prefix_is_counted_once_and_cannot_depend_on_future_commands(self):
        start = replay.Step("Start", True, "active", ("a", "b"))
        left = replay.Trial("P", (start, replay.Step("A", False, "active", ())), True)
        right = replay.Trial("P", (start, replay.Step("B", True, "closed", ("done",))), True)
        summary = replay.inventory([left, right])["P"]
        self.assertEqual((2, 3, 2, 1, 3, 1, 0), tuple(summary[key] for key in gate.COUNTS))
        swapped = replay.Trial("P", (replay.Step("Start", True, "active", ("b", "a")), right.steps[1]), True)
        with self.assertRaisesRegex(ValueError, "Future input"):
            replay.inventory([left, swapped])
        pinned = {"P": list(map(str, replay.inventory([right])["P"].values()))}
        with self.assertRaisesRegex(ValueError, "Review"):
            replay.checked_inventory([swapped], pinned)
        with tempfile.TemporaryDirectory() as folder:
            proposal = Path(folder) / "inventory.tsv"
            with self.assertRaisesRegex(ValueError, "Review"):
                replay.checked_inventory([right], {}, proposal)
            self.assertEqual(pinned, read_rows(proposal.read_text(), gate.INVENTORY_WIDTH))


class ObservationTest(unittest.TestCase):
    def setUp(self):
        self.trial = replay.Trial("Race", (replay.Step("Issue", True, "pending", ("a", "b")),
                                           replay.Step("Reject", False, "pending", ())), True)
        self.lines = "0\t0\tIssue\ttrue\tpending\ta,b\n0\t1\tReject\tfalse\tpending\t\n"
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / "test.observations"
        self.controls = {"lag": ["Race/Issue,Reject", "1", "effects", "b,a"]}

    def compare(self, output):
        self.path.write_text(output)
        return replay.compare(self.path, [self.trial])

    def test_observed_counts_are_measured_from_output(self):
        self.assertFalse(self.compare(self.lines))
        self.assertEqual(replay.inventory([self.trial]), replay.observed_inventory(self.path, [self.trial]))
        self.assertTrue(self.compare(self.lines.replace("a,b", "a")))
        self.assertEqual(1, replay.observed_inventory(self.path, [self.trial])["Race"]["effects"])

    def test_truncated_extra_wrong_case_wrong_command_and_malformed_observations(self):
        for bad in ("", self.lines.splitlines()[0], self.lines + "\n", self.lines.replace("0\t1", "1\t0"),
                    self.lines.replace("Issue", "Reject"), self.lines.replace("a,b", "a,,b"),
                    self.lines.replace("true", "maybe"), self.lines.replace("pending", "")):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                self.compare(bad)

    def test_every_effect_order_multiplicity_and_silence(self):
        for bad in ("b,a", "a,b,b", "b", ""):
            self.assertEqual("effects", self.compare(self.lines.replace("a,b", bad))[0].field)
        self.assertEqual(2, self.compare(self.lines.rstrip("\n") + "unexpected\n")[0].step)

    def test_only_the_expected_first_divergence_counts(self):
        bad = self.lines.replace("a,b", "b,a")
        cases = replay.require_detection(self.controls, [self.trial], self.compare(bad))
        self.assertEqual("Race.1.Issue.effects", cases["lag"]["expected"])
        for output in (self.lines, bad.replace("true", "false"), bad.replace("b,a", "b"),
                       self.lines.replace("false", "true")):
            with self.subTest(output=output), self.assertRaises(ValueError):
                replay.require_detection(self.controls, [self.trial], self.compare(output))

    def test_source_edit_must_have_exactly_the_expected_anchors(self):
        for source in ("", "a a"):
            with self.assertRaisesRegex(ValueError, "Stale Kotlin mutation"):
                replace(source, "a", "x")

    def test_private_mutation_switches_and_observers_cannot_ship(self):
        with self.assertRaisesRegex(ValueError, "Missing production classes"):
            replay.check_isolation(self.temp.name)
        production = Path(self.temp.name) / "Production.class"
        production.write_bytes(b"test")
        replay.check_isolation(self.temp.name)
        for marker in (b"ssh.fault", b"cbssh.mutation", b"org/connectbot/sshlib/client/verification/History"):
            production.write_bytes(marker)
            with self.assertRaisesRegex(ValueError, "Verification code in production"):
                replay.check_isolation(self.temp.name)


class PlusGateTest(unittest.TestCase):
    def setUp(self):
        self.rows = {"REQ": dict(level=4)}
        self.inventory = {"Race": ["schedule", "1", "1", "1", "0", "1", "0", "0", "a" * 64]}
        self.transitions = {}
        self.links = {"REQ": ["Race", "lag"]}
        self.mutations = {"lag": ["Race/A", "1", "effects", "late"]}
        self.controls = {"Correspondence/lag": ["KotlinReplay", "Race.1.A.effects"]}
        self.cases = {
            "Correspondence/machines": dict(kind="model", module="CorrespondenceMenus", properties=["Export"]),
            "Correspondence/schedules": dict(kind="model", module="ReplayPrograms", properties=["Export"]),
            "Correspondence/coverage-Race": dict(kind="correspondence", module="KotlinReplay", divergences=0,
                                                 measured=gate.declaration(self.inventory["Race"])),
            "Correspondence/transitions": dict(kind="transitions", module="KotlinReplay", observed={}),
            "Correspondence/lag": dict(kind="control", module="KotlinReplay", clean=True, path="Race/A",
                                       step=1, op="A", field="effects", correct="ok", actual="late",
                                       expected="Race.1.A.effects"),
        }

    def evaluate(self):
        return gate.evaluate_plus(self.rows, self.cases, self.inventory, self.links, self.mutations, self.controls, self.transitions)

    def test_only_l4_evidence_can_be_promoted(self):
        results, errors = self.evaluate()
        self.assertEqual([], errors)
        self.assertEqual(1, results["l4plus"])
        self.assertEqual(0, results["divergences"])
        self.rows["REQ"]["level"] = 3
        self.assertEqual(0, self.evaluate()[0]["l4plus"])

    def test_no_missing_or_unmapped_family(self):
        self.links.clear()
        self.assertTrue(self.evaluate()[1])

    def test_continuation_schedules_are_a_measured_subset_of_programs(self):
        self.inventory["CallTasks"] = ["schedule", "1", "2", "2", "0", "1", "1", "1", "c" * 64]
        self.links["REQ"][0] += ";CallTasks"
        results, errors = self.evaluate()
        self.assertTrue(errors)
        self.assertEqual(1, results["declared"]["continuation_schedules"])
        self.assertEqual(0, results["covered"].get("continuation_schedules", 0))
        case = self.cases["Correspondence/coverage-CallTasks"] = self.cases["Correspondence/coverage-Race"].copy()
        case["measured"] = gate.declaration(self.inventory["CallTasks"])
        results, errors = self.evaluate()
        self.assertFalse(errors)
        self.assertEqual(2, results["covered"]["schedules"])
        self.assertEqual(1, results["covered"]["continuation_schedules"])
        self.assertEqual(1, results["covered"]["choices"])
        case["measured"]["choices"] = 0
        self.assertTrue(self.evaluate()[1])

    def test_missing_or_extra_evidence(self):
        for key in list(self.cases):
            case = self.cases.pop(key)
            self.assertTrue(self.evaluate()[1])
            self.cases[key] = case
        self.cases["Correspondence/extra"] = {}
        self.assertTrue(self.evaluate()[1])

    def test_changed_or_missing_kotlin_transition_fails_closed(self):
        self.transitions.update({"M/@Init": ["Idle"], "M/Idle.OnA": ["A"]})
        self.inventory["M"] = ["menu", "1", "1", "1", "0", "1", "0", "0", "b" * 64]
        self.links["REQ"][0] = "M;Race"
        self.cases["Correspondence/coverage-M"] = dict(kind="correspondence", module="KotlinReplay",
                                                       divergences=0, measured=gate.declaration(self.inventory["M"]))
        case = self.cases["Correspondence/transitions"]
        case["observed"] = self.transitions.copy()
        results, errors = self.evaluate()
        self.assertFalse(errors)
        self.assertEqual(1, results["covered"]["kotlin_transitions"])
        self.assertEqual(1, results["covered"]["starts"])
        case["observed"]["M/Idle.OnA"] = ["B"]
        self.assertEqual(0, self.evaluate()[0]["l4plus"])
        case["observed"] = {"M/@Init": ["Idle"]}
        self.assertTrue(self.evaluate()[1])

    def test_wrong_counter_or_same_count_different_trace(self):
        case = self.cases["Correspondence/coverage-Race"]
        for change in (dict(transitions=0), dict(effects=2), dict(digest="b" * 64)):
            case["measured"] = dict(gate.declaration(self.inventory["Race"]), **change)
            self.assertTrue(self.evaluate()[1])
        case.update(measured=gate.declaration(self.inventory["Race"]), divergences=1)
        self.assertTrue(self.evaluate()[1])
        self.assertEqual(1, self.evaluate()[0]["divergences"])
        for bad in (None, False, "0", -1):
            case["divergences"] = bad
            results, errors = self.evaluate()
            self.assertTrue(errors)
            self.assertIsNone(results["divergences"])

    def test_invalid_clean_or_wrong_diagnosis(self):
        key = "Correspondence/lag"
        case = self.cases[key]
        for field, value in (("clean", False), ("path", "Race/B"), ("step", 2), ("actual", "other"),
                             ("correct", "late"), ("field", "state"), ("op", "B")):
            self.cases[key] = dict(case, **{field: value})
            self.assertTrue(self.evaluate()[1])

    def test_reject_mutation_from_unrelated_family(self):
        self.mutations["lag"][0] = "Other/A"
        self.assertTrue(any("replay family" in error for error in self.evaluate()[1]))
