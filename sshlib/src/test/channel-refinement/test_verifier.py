"""Regression tests for the evidence gate, independent of Gradle's real proof run."""

import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

from adapters import FAULTS, detect, histories, packaged_runtime, required_inputs
from differential import compare, inputs
from controls import CONTROLS
from verify import ACTORS, JVM_MODULES, MODULES, REQUIRED, audit, audit_adapter_controls, check_jar, check_modules


class EvidenceGate(unittest.TestCase):
    def test_proof_dependencies_and_failures(self):
        checked = []
        source = Path(__file__).resolve().parent
        self.assertEqual(set(MODULES) - set(JVM_MODULES) - {"Compiled", "Kernel", "Controls"},
                         {p.stem for p in source.glob("*.lean")} - {"Scenarios"})
        with TemporaryDirectory() as folder:
            work = Path(folder)
            modules = ("Conclusion", "Premise")
            (work / "Premise.lean").write_text("")
            last = work / "Conclusion.lean"
            last.write_text("import Premise\n")
            check_modules(work, lambda *args: checked.append(args[-1]), modules)
            self.assertEqual(checked, ["Premise.lean", "Conclusion.lean"])

            def fail(*args):
                self.assertEqual(args[-1], "Premise.lean")
                raise RuntimeError("Unproved premise")

            with self.assertRaisesRegex(RuntimeError, "Unproved premise"):
                check_modules(work, fail, modules)
            last.write_text("import Missing\n")
            with self.assertRaisesRegex(ValueError, "Unexpected import"):
                check_modules(work, fail, modules)

    def test_actor_theorems_are_audited(self):
        import re

        source = Path(__file__).resolve().parent
        declared = set()
        for module in ACTORS:
            body = (source / f"{module}.lean").read_text()
            self.assertNotRegex(body, r"\b(sorry|axiom|native_decide|unsafe)\b")
            declared.update("Actors." + th for th in re.findall(r"^theorem (\w+)", body, re.M))
        self.assertEqual(declared, {n for n in REQUIRED if n.startswith("Actors.")})
        for name in ("buffered_execution", "buffered_prefix", "claim_once", "dispatch_owner", "reader_total",
                     "every_actor_execution", "finite_actor_execution", "actors_total",
                     "step_exact", "resolves", "promotion_matches_insert", "key_step", "writer_check"):
            self.assertIn("Actors." + name, declared)

    def test_axiom_boundary(self):
        strict = "'SSH.simulation' does not depend on any axioms"
        outer = "'SSH.every_execution' depends on axioms: [propext, Quot.sound]"
        expected = ["simulation", "every_execution"]
        valid = strict + "\n" + outer
        audit(valid, expected)
        for bad in ("", strict, outer, valid + "\n" + strict, valid + "\nwarning: skipped proof",
                    valid.replace("does not depend on any axioms", "depends on axioms: [propext]"),
                    valid.replace("Quot.sound", "sorryAx"), valid.replace("Quot.sound", "unproved"),
                    valid.replace("Quot.sound", "Classical.choice")):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                audit(bad, expected)

    def test_reviewed_obligations_and_controls(self):
        cases = (
            (REQUIRED, "pending_exact issued_owner simulation finite_refinement infinite_refinement all_schedules every_execution "
                       "reply_ownership successful_trace one_accepted_program at_most_once exit_once allowed_result "
                       "cancelled_before_selection shutdown_silent public_history authorized_packet "
                       "no_repeated_grant fifo_prefix public_result failure_history public_exit "
                       "session_guard dispatch_refines finite_execution every_schedule routed_execution "
                       "slot_boundary slot_targets reachable_slots settlement_once finite_history "
                       "retention_step committed_delivery recorded_receipt recorded_decision peer_delivery"),
            ([c.name for c in CONTROLS], "always_pending held_before_write lost_owner overwrite silent_steals repeat_start miss_subsystem forgot_write "
                                        "early_reply flip_reply complete_first consume_refusal drop_abort "
                                        "ignore_queued_close close_as_refusal unsolicited lost_exit wrong_channel_type "
                                        "reuse_session ignore_closed"),
            ([c.name for c in FAULTS], "no-selection wrong-peer refuse-success optimistic early-receipt "
                                     "answer-silent skip-disconnect skip-peer-close wrong-error ignore-cancellation "
                                     "lose-accepted-reply reverse-writes stale-entry wrong-promise-failure"),
        )
        for names, baseline in cases:
            self.assertEqual(len(set(names)), len(names))
            self.assertFalse(set(baseline.split()) - set(names))

    def test_replay_rejects_a_reduced_schedule_set(self):
        row = ["ordinary", "open", "87", "", "", "free/idle/waiting", "-", ""]
        for rows in ([], [row], [row, row], [row[:-1]]):
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                histories(rows)

    def test_same_operation_count_cannot_hide_changed_participants(self):
        rows = [[name, op, arg, "", "", "", "-", ""]
                for name, operations in required_inputs().items() for op, arg in operations]
        histories(rows)
        for name, op, changed in (("wrongLocal", "success", "0"), ("crossed", "exec", "0"),
                                  ("queued", "cancel", "0"), ("unsigned", "open", "87"),
                                  ("directReuse", "open", "98")):
            modified = [row.copy() for row in rows]
            next(row for row in modified if row[:2] == [name, op])[2] = changed
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, name):
                histories(modified)

    def test_a_control_must_diverge_at_its_own_observation(self):
        fault = next(f for f in FAULTS if f.name == "optimistic")
        opened = ["ordinary", "open", "87", "", "", "free/idle/waiting", "-", ""]
        request = ["ordinary", "exec", "0", "exec/87/1/cmd0", "waiting", "owed-start/idle/waiting", "-", "waiting"]
        expected = [opened, request]
        optimistic = request.copy()
        optimistic[4] = "yes"
        detect(fault, expected, [opened, optimistic])
        for changed in (expected, [opened, request[:4] + ["no"] + request[5:]],
                        [opened, request[:3] + [""] + request[4:]], [request, optimistic]):
            with self.subTest(changed=changed), self.assertRaises(ValueError):
                detect(fault, expected, changed)

    def test_aggregate_requires_all_steps_even_after_divergence(self):
        rows = [[name, op, arg, "", "", "", "-", ""]
                for name, operations in required_inputs().items() for op, arg in operations]
        groups = histories(rows)
        observed = []
        for fault in FAULTS:
            result = [row.copy() for row in groups[fault.history]]
            next(row for row in result if row[1] == fault.step)[fault.column] = fault.observed
            observed.extend([[fault.name, *row] for row in result])
        audit_adapter_controls(groups, observed)
        for bad in (observed[:-1], observed[1:], observed[::-1], [*observed, observed[-1]],
                    [["unrelated", *observed[0][1:]], *observed[1:]]):
            with self.assertRaises(ValueError):
                audit_adapter_controls(groups, bad)

    def test_cancelled_caller_cannot_hide_a_wrong_promise_failure(self):
        fault = next(f for f in FAULTS if f.name == "wrong-promise-failure")
        peer = ["cancelClose", "remote", "0", "", "cancelled", "free/idle/unknown", "-"]
        expected = [peer + ["failed-TransportException"]]
        detect(fault, expected, [peer + ["failed-IllegalStateException"]])
        for actual in ("waiting", "yes", "failed-TransportException"):
            with self.subTest(actual=actual), self.assertRaises(ValueError):
                detect(fault, expected, [peer + [actual]])

    def test_replay_loads_the_library_jar_before_the_test_classes(self):
        with TemporaryDirectory() as tmp:
            jar = Path(tmp) / "library.jar"
            jar.write_bytes(b"checked")
            runtime = os.pathsep.join([str(jar), "tests", "dependencies"])
            self.assertEqual(packaged_runtime(runtime, "main", jar), runtime)
            for invalid in ("tests", runtime + os.pathsep + "main", runtime + os.pathsep + str(jar)):
                with self.assertRaises(ValueError):
                    packaged_runtime(invalid, "main", jar)
            other = jar.with_name("stale.jar")
            other.write_bytes(b"other")
            with self.assertRaises(ValueError):
                packaged_runtime(runtime, "main", other)

    def test_direct_jvm_probe_requires_every_input_and_callback(self):
        rows = [f"{name}\tfields\tbitfalse\t" + ("callback" if index < 28 else "")
                for index, name in enumerate(inputs())]
        full = "\n".join(rows)
        self.assertEqual(compare(full, full), 611)
        for bad in (rows[:-1], rows[::-1], [rows[0], *rows[0:-1]], [*rows, rows[-1]]):
            with self.assertRaisesRegex(ValueError, "input"):
                compare("\n".join(bad), "\n".join(bad))
        with self.assertRaisesRegex(ValueError, "callback"):
            compare(full.replace("callback", ""), full)
        with self.assertRaisesRegex(ValueError, "disagreement"):
            compare(full.replace("fields", "reordered", 1), full)
        with self.assertRaisesRegex(ValueError, "disagreement"):
            compare(full, full, corrupted=True)

    def test_packaged_classes_are_the_proof_inputs(self):
        with TemporaryDirectory() as folder:
            root = Path(folder)
            jar = root / "lib.jar"
            path = "org/connectbot/sshlib/client/ChannelRequests"
            files = {path + ".class": b"request", path + "Kt.class": b"response"}
            (root / path).parent.mkdir(parents=True)
            for name, contents in files.items():
                (root / name).write_bytes(contents)

            def check(entries):
                with ZipFile(jar, "w") as archive:
                    for name, contents in entries.items():
                        archive.writestr(name, contents)
                self.assertEqual(check_jar(root, jar), files)

            check(files)
            for invalid in ({}, {**files, path + ".class": b"different"},
                            {**files, "META-INF/versions/25/" + path + ".class": b"override"},
                            {**files, "Adapter.class": b"cbssh.channel.fault"}):
                with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                    check(invalid)


if __name__ == "__main__":
    unittest.main()
