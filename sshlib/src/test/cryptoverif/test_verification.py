"""Fail closed on stale, partial or misleading verification evidence."""
from collections import Counter
from itertools import product
import hashlib
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from bindings import bindings, matches_once, process, read_model, tokens, verify_bindings, verify_control_terms
from mutations import CHANGES
from proofs import CONTROLS, archive, check_verdict, inventory, verify_run
from report import REQUIRED, audit_witnesses
from replay import Divergence, omissions, stops, verify_traces
from review import inputs_digest, review_row
from witnesses import BYTE_CHECKS, SCENARIOS, compare, expected, profiles


class VerdictTest(unittest.TestCase):
    def test_proof_evidence_must_match_the_model_and_final_log(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory) / "proofs" / "example"
            work.mkdir(parents=True)
            (work / "model.ocv").write_text("process")
            (work / "diagnostics.log").write_text("")
            (work / "proof.log").write_text(self.proved + self.done)
            row = dict(name="example", goals="hybrid", results=[self.proved.strip()], warnings=[],
                       model_sha256=hashlib.sha256(b"process").hexdigest(), unproved=[])
            verify_run(Path(directory), row, {self.goal})
            for changes in (dict(results=[]), dict(warnings=["Warning:"]), dict(model_sha256="0" * 64)):
                with self.assertRaises(ValueError):
                    verify_run(Path(directory), row | changes, {self.goal})
            (work / "proof.log").write_text(self.proved)
            with self.assertRaises(ValueError):
                verify_run(Path(directory), row, {self.goal})

    def test_inputs_digest_changes_on_model_or_client_drift(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            model = root / "sshlib/src/test/cryptoverif/records.ocv"
            client = root / "sshlib/src/main/kotlin/Client.kt"
            for path in (model, client):
                path.parent.mkdir(parents=True)
                path.write_text("base")
            baseline = inputs_digest(root)
            for path in (model, client):
                path.write_text("changed")
                self.assertNotEqual(inputs_digest(root), baseline)
                path.write_text("base")

    def test_matching_query_cannot_hide_changes_to_assumptions_or_probability_terms(self):
        source = "param N.\nproba P.\nexpand PRF(K, m, out, derive, P).\nprocess"
        lines = ["RESULT Proved secrecy of key up to probability 2 * N * P(time_1)",
                 "RESULT time_1 = t + N * time(derive)"]

        def review(model=source, results=lines, library="default"):
            return review_row("case", library, model, results)

        baseline = review()
        self.assertEqual(review(source + " (* harmless (* nested *) comment *)", lines[::-1]), baseline)
        self.assertNotEqual(review(source.replace("PRF", "Other")), baseline)
        self.assertNotEqual(review(library="pq"), baseline)
        self.assertNotEqual(review(results=[s.replace("2 * N", "4 * N") for s in lines]), baseline)
        self.assertNotEqual(review(results=[lines[0]]), baseline)
        self.assertNotEqual(review(results=[lines[0].split(" up to")[0], lines[1]]), baseline)

    def test_each_record_direction_must_lose_delivery_independently(self):
        # A dead ReadD still proves the delivery implication and the ReadC control.
        for label in "CD":
            controls = [control for control in CONTROLS.values()
                        if control.parent == "records"
                        and any(f"event Delivered(i, {label}," in old for old, _ in control.edits)]
            self.assertEqual(len(controls), 1, f"Missing delivery control for {label}")
            self.assertEqual(controls[0].conclusions, ("inj-event(Delivered(",))

    goal = "secrecy of C with public variables D"
    proved = "RESULT Proved " + goal + " up to probability P(t)\n"
    done = "All queries proved.\n"

    def test_archive_override_must_match_digest(self):
        with tempfile.TemporaryDirectory() as directory:
            file = Path(directory) / "unreviewed.tar.gz"
            file.write_bytes(b"different version")
            with patch.dict("os.environ", CRYPTOVERIF_ARCHIVE=str(file)), self.assertRaises(ValueError):
                archive()

    def test_match_whole_conclusion_independently_of_bound(self):
        output = "Proof of secrecy failed:\n" + self.proved + "RESULT time_1 = t\n" + self.done
        self.assertEqual(check_verdict("hybrid", {self.goal}, output, ""), [])
        for broken in (self.done, self.proved, output + self.done, self.proved + output,
                       output.replace("with public variables D", ""), output.replace("C with", "D with"),
                       output.replace(self.done, "RESULT Could not prove X.\n" + self.done)):
            with self.subTest(broken=broken), self.assertRaises(ValueError):
                check_verdict("hybrid", {self.goal}, broken, "")
        with self.assertRaises(ValueError):
            check_verdict("hybrid", {self.goal}, output, "Warning: unexpected\n")

    def test_control_requires_specific_lost_goal_and_all_others(self):
        output = self.proved + "RESULT Could not prove agreement.\n"
        goals = {self.goal, "agreement"}
        check_verdict("hybrid", goals, output, "", ["agreement"])
        for broken in (self.done, output.replace("agreement", "other"), output.replace(self.proved, "")):
            with self.subTest(broken=broken), self.assertRaises(ValueError):
                check_verdict("hybrid", goals, broken, "", ["agreement"])

    def test_reviewed_denominators(self):
        counts = {group: len(items) for group, items in inventory().items()}
        self.assertEqual(counts, {"legacy-auth": 2, "legacy-keys": 8, "hybrid": 8,
                                  "schedule": 17, "records": 2, "cutover": 4})
        self.assertEqual(len(REQUIRED), 14)
        self.assertEqual(sum(counts[group] for group in REQUIRED.values()), 105)
        self.assertEqual(len(CONTROLS), 19)
        variants = {name for name in REQUIRED if name.startswith(("initial-", "rekey-"))}
        self.assertEqual({c.parent for c in CONTROLS.values() if "inj-event(endC(" in c.conclusions}, variants)
        self.assertEqual({c.parent for c in CONTROLS.values() if not c.conclusions}, variants)
        self.assertEqual(Counter(c.parent for c in CONTROLS.values() if c.parent not in variants),
                         {"records": 2, "cutover": 3, "key-schedule": 2})
        self.assertEqual({c.divergence for c in CONTROLS.values()},
                         {"agreement", "transcript", "Install", "Rekey", "delivery.C", "delivery.D",
                          "Old", "switch", "New"})
        self.assertEqual(CONTROLS["swapped-kexinit"].changed_terms, ("client-transcript", "server-transcript"))
        for control in CONTROLS.values():
            self.assertIn(control.parent, REQUIRED)


class BindingTest(unittest.TestCase):
    def test_binding_inventory_and_witness_names(self):
        rows = list(bindings())
        self.assertEqual(Counter(row.group for row in rows),
                         {"hybrid": 19, "schedule": 19, "records": 6, "cutover": 8})
        checks = expected("Accept", capture=True)
        normal = expected("Accept")
        extra = {f"{epoch}.{key}" for epoch in ("initial", "rekey") for key in BYTE_CHECKS.split()}
        self.assertEqual(set(checks) - set(normal), extra)
        self.assertEqual(len(extra) * len(profiles()), 108)
        used = {f"{epoch}.{name}" for row in rows for epoch in row.epochs for name in row.observations}
        self.assertLessEqual(used, set(checks))
        self.assertLessEqual(extra, used)

    def test_duplicate_adjacent_terms_do_not_count_as_one(self):
        term = next(row.term for row in bindings() if row.name == "client-secret")
        self.assertTrue(matches_once(tokens(term), term))
        self.assertFalse(matches_once(tokens(term + "\n" + term), term))
        self.assertFalse(matches_once(tokens("other" + term), term))

    def test_swapped_inputs_fail_even_with_unchanged_verdict_and_covering_comment(self):
        row = next(b for b in bindings() if b.name == "client-transcript")
        changed = row.term.replace("initCC, initSC", "initSC, initCC")
        model = f"proof {{ {row.term} }}\nletfun combine(a,b) = f(a,b).\n(* (* nested *) {row.term} *)\n{changed}"
        body = process(model, "hybrid")
        self.assertNotIn(tokens(row.term), body)
        self.assertIn(tokens(changed), body)
        cases = [{"name": f"{epoch}-odh", "goals": "hybrid"} for epoch in row.epochs]
        with patch("bindings.bindings", return_value=[row]), patch("bindings.read_model", return_value=body):
            with self.assertRaisesRegex(ValueError, "client-transcript"):
                verify_bindings(cases, {})
        with patch("bindings.bindings", return_value=[row]), patch("bindings.read_model", return_value=tokens(row.term)):
            with self.assertRaisesRegex(ValueError, "initial.transcriptBytes"):
                verify_bindings(cases, {"captures": {suite: [] for suite in profiles()}})

    def test_agreeing_but_incorrect_transcripts_must_change_both_bindings(self):
        spec = CONTROLS["swapped-kexinit"]
        original = "\n".join(row.term for row in bindings() if row.group == "hybrid" and "initial" in row.epochs)
        case = {"name": "swapped-kexinit", "goals": "hybrid"}
        for count in (0, 1, 2):
            model = original
            for before, after in spec.edits[:count]:
                model = model.replace(before, after)
            with patch("bindings.read_model", return_value=tokens(model)):
                if count == 2:
                    self.assertEqual(verify_control_terms([case]), {"swapped-kexinit": list(spec.changed_terms)})
                else:
                    with self.assertRaisesRegex(ValueError, "Unexpected term changes"):
                        verify_control_terms([case])

    def test_model_must_be_the_proved_file(self):
        with tempfile.TemporaryDirectory() as directory, patch("bindings.BUILD", Path(directory)):
            model = Path(directory, "proofs", "records", "model.ocv")
            model.parent.mkdir(parents=True)
            model.write_text("process\nchanged")
            with self.assertRaisesRegex(ValueError, "changed after proof"):
                read_model({"name": "records", "model_sha256": "0" * 64})


class WitnessTest(unittest.TestCase):
    def test_saved_summaries_require_the_actual_jvm_inputs_and_observations(self):
        profile, params = next(iter(profiles().items()))
        change = next(m for m in CHANGES if m.profile == profile)
        trace = {profile: ["initial.endS", "initial.endC"]}
        accept = profile + "/Accept"
        evidence = dict(trials={accept: expected("Accept")}, traces=trace,
                        captures={profile: expected("Accept", capture=True)}, capture_traces=trace,
                        controls={change.name: ["Divergence=" + change.divergence]})
        with tempfile.TemporaryDirectory() as directory, patch("report.profiles", return_value={profile: params}), \
                patch("report.SCENARIOS", ("Accept",)), patch("report.CHANGES", [change]):
            build = Path(directory)
            for name, identifier, fault, key in (("client", accept, "-", "trials"), ("clean", profile, "-", "captures"),
                                                  ("mutants", change.name, change.name, "controls")):
                request = "\t".join([identifier, "Accept", fault, *params])
                response = "\t".join([identifier, ",".join(evidence[key][identifier])])
                if fault == "-":
                    response += "\tinitial.endS,initial.endC"
                (build / f"{name}.inputs").write_text(request + "\n")
                (build / f"{name}.observations").write_text(response + "\n")
            audit_witnesses(build, evidence)
            for path in build.iterdir():
                valid = path.read_text()
                for broken in ("", valid + valid, valid.replace("Accept", "Short") if path.suffix == ".inputs"
                               else valid.replace("initial.", "rekey.")):
                    with self.subTest(path=path.name, broken=broken[:24]), self.assertRaises(ValueError):
                        path.write_text(broken)
                        audit_witnesses(build, evidence)
                path.write_text(valid)

    def test_every_milestone_must_appear_once_in_order_in_each_trace(self):
        path = []
        for epoch in ("initial", "rekey"):
            for step in ("endS", "endC", "Schedule", "SendNewKeys", "ReceiveNewKeys", "Active",
                         "Sent.C.0", "Delivered.C.0", "Sent.D.0", "Delivered.D.0",
                         "Sent.C.1", "Delivered.C.1", "Sent.D.1", "Delivered.D.1"):
                path.append(epoch + "." + step)
        models = {name: name for name in REQUIRED if not name.startswith("upstream-")}
        replay = {"models": models.copy(), "traces": {v + "/" + b: path.copy()
                  for v in ("odh", "kem", "kem-pq") for b in ("left", "right")},
                  "blocked": list(map(list, stops())), "omitted": list(map(list, omissions()))}
        suites = profiles()
        evidence = {key: {suite: path.copy() for suite in suites} for key in ("traces", "capture_traces")}
        traces = [*replay["traces"].values(), *evidence["traces"].values(), *evidence["capture_traces"].values()]

        def verify():
            verify_traces(replay, models, evidence, suites)

        def rejected(reason):
            with self.assertRaises(Divergence, msg=reason):
                verify()

        verify()
        for key, count in (("blocked", 37), ("omitted", 25)):
            checks = replay[key]
            self.assertEqual(len(set(map(tuple, checks))), count)
            last = checks.pop()
            rejected(f"missing {key} test")
            checks.append(last)
        self.assertEqual((len(traces), len(path)), (24, 28))
        for i, event in enumerate(path):
            missing = path[:i] + path[i + 1:]
            for n, trace in enumerate(traces):
                trace[:] = missing
                rejected(f"missing {event} in trace {n}")
                trace[:] = path[:i] + [event] + path[i:]
                rejected(f"duplicate {event} in trace {n}")
                if i:
                    trace[:] = path[:i - 1] + [event, path[i - 1]] + path[i + 1:]
                    rejected(f"reordered {event} in trace {n}")
                trace[:] = path
            # Both sides can agree on an incomplete trace.
            for trace in traces:
                trace[:] = missing
            rejected(f"shared omission of {event}")
            for trace in traces:
                trace[:] = path
        verify()

    def test_every_declared_pair_and_refusal_is_required(self):
        kex = ("mlkem768x25519-sha256", "mlkem768nistp256-sha256", "mlkem1024nistp384-sha384")
        ciphers = ("aes128-gcm@openssh.com", "aes256-gcm@openssh.com", "chacha20-poly1305@openssh.com")
        suites = profiles()
        self.assertEqual(Counter((row[0], row[4]) for row in suites.values()), Counter(product(kex, ciphers)))
        self.assertEqual(len(set(SCENARIOS)), 9)
        self.assertEqual(len({m.name for m in CHANGES}), 8)
        for control in CHANGES:
            self.assertIn(control.profile, suites)
            self.assertIn(control.divergence, expected("Accept"))
        for scenario in SCENARIOS:
            checks = expected(scenario)
            self.assertEqual(len(set(checks)), len(checks))
        self.assertEqual(sum(len(expected(s)) for s in SCENARIOS) * len(suites), 2538)

    def test_missing_duplicate_or_reordered_evidence(self):
        with tempfile.TemporaryDirectory() as directory:
            file = Path(directory) / "observations"
            required = {"a": ["pin", "keys"]}
            valid = "a\tpin,keys\n"
            file.write_text(valid)
            self.assertEqual(compare(file, required), (required, {}))
            with self.assertRaises(ValueError):
                compare(file, required, {"a": "profile"})
            file.write_text("a\tpin,keys\tinitial.endS,initial.endC\n")
            self.assertEqual(compare(file, required, {"a": "profile"}),
                             (required, {"profile": ["initial.endS", "initial.endC"]}))
            with self.assertRaises(ValueError):
                compare(file, required)
            for broken in ("", valid + valid, "a\tkeys,pin\n", "a\tpin\n", "a\tDivergence=pin\n"):
                file.write_text(broken)
                with self.subTest(broken=broken), self.assertRaises(ValueError):
                    compare(file, required)
