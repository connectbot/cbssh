"""Fail closed on stale, partial or misleading verification evidence."""
from collections import Counter
from itertools import product
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from bindings import bindings, matches_once, process, read_model, tokens, verify_bindings, verify_control_terms
from mutations import CHANGES
from proofs import CONTROLS, archive, check_verdict, inventory
from report import REQUIRED
from witnesses import BYTE_CHECKS, SCENARIOS, compare, expected, profiles


class VerdictTest(unittest.TestCase):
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
        self.assertEqual(len(CONTROLS), 5)
        self.assertEqual([name for name, spec in CONTROLS.items() if not spec.conclusions], ["swapped-kexinit"])
        self.assertEqual(CONTROLS["swapped-kexinit"].changed_terms, ("client-transcript", "server-transcript"))
        for control in CONTROLS.values():
            self.assertIn(control.parent, REQUIRED)


class BindingTest(unittest.TestCase):
    def test_binding_inventory_and_witness_names(self):
        rows = list(bindings())
        self.assertEqual(Counter(row.group for row in rows),
                         {"hybrid": 19, "schedule": 16, "records": 6, "cutover": 7})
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
            self.assertEqual(compare(file, required), required)
            for broken in ("", valid + valid, "a\tkeys,pin\n", "a\tpin\n", "a\tDivergence=pin\n"):
                file.write_text(broken)
                with self.subTest(broken=broken), self.assertRaises(ValueError):
                    compare(file, required)
