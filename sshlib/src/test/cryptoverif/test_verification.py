"""Fail closed on stale, partial or misleading verification evidence."""
from collections import Counter
from itertools import product
import hashlib
from io import BytesIO
from pathlib import Path
import re
import tempfile
import unittest
from unittest.mock import patch

from bindings import bindings, matches_once, process, read_model, tokens, verify_bindings, verify_control_terms
from game import Game
from proofs import CONTROLS, archive, check_verdict, inventory, verify_run
from report import REQUIRED, audit_witnesses
from replay import Divergence, Epoch, compare_exchange, omissions, required_trace, stops, verify_traces
from review import BOUNDS, BOUNDS_HEADER, HEADER, bound_rows, check_review, inputs_digest, review_row
from witnesses import BYTE_CHECKS, CHANGES, SCENARIOS, compare, expected, profiles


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

    def test_bound_report_names_the_changed_query_and_preserves_the_review(self):
        source = "param N.\nproba P.\nexpand PRF(K, m, out, derive, P).\nprocess"
        lines = ["RESULT Proved secrecy of key up to probability 2 * N * P(time_1)",
                 "RESULT time_1 = t + N * time(derive)"]
        case = dict(name="sample", library="default", results=lines)
        with tempfile.TemporaryDirectory() as directory:
            build = Path(directory)
            model = build / "proofs/sample/model.ocv"
            model.parent.mkdir(parents=True)
            model.write_text(source)
            review, bounds = build / "expected.tsv", build / "expected-bounds.tsv"
            review.write_text(HEADER + "\n" + review_row("sample", "default", source, lines) + "\n")
            baseline = BOUNDS_HEADER + "\nsample\tkey\t2 * N * P(time_1)\n"
            bounds.write_text(baseline)
            with patch("review.REVIEW", review), patch("review.BOUNDS", bounds):
                check_review(build, [case])
                changed = [lines[0].replace("2 *", "4 *"), lines[1]]
                with self.assertRaisesRegex(ValueError, "bounds"):
                    check_review(build, [case | dict(results=changed)])
                diff = (build / "review.diff").read_text()
                self.assertIn("-sample\tkey\t2 * N", diff)
                self.assertIn("+sample\tkey\t4 * N", diff)
                self.assertEqual(bounds.read_text(), baseline)
                with self.assertRaisesRegex(ValueError, "bounds"):
                    check_review(build, [case | dict(results=[lines[0], lines[1] + " + t"])])
                check_review(build, [case])
                self.assertFalse((build / "review.diff").exists())

    def test_bound_extraction_rejects_unresolved_times_and_ambiguous_queries(self):
        line = "RESULT Proved secrecy of key up to probability P(time_1)"
        time = "RESULT time_1 = t"
        for invalid in ([line], [line, line, time], [line, time, time], [line, time, "RESULT time_2 = t"],
                        [line.replace("P(time_1)", "")], ["RESULT Proved something unfamiliar"]):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                bound_rows("example", invalid)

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

    def test_download_checks_bytes_even_when_the_cache_key_is_the_digest(self):
        from proofs import SHA512

        with (patch.dict("os.environ", CRYPTOVERIF_ARCHIVE=""),
              patch("urllib.request.urlopen", return_value=BytesIO(b"different version")) as fetch):
            with self.assertRaisesRegex(ValueError, "reviewed opam digest"):
                archive()
        fetch.assert_called_once_with(f"https://opam.ocaml.org/cache/sha512/{SHA512[:2]}/{SHA512}", timeout=60)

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

    def test_qualified_traffic_requires_both_installs_and_both_roles_in_every_configuration(self):
        traffic = {f"traffic-{epoch}-{variant}" for epoch in ("initial", "rekey")
                   for variant in ("odh", "kem", "kem-pq")}
        self.assertEqual({case for case, group in REQUIRED.items() if group == "traffic"}, traffic)
        goals = inventory()["traffic"]
        self.assertIn("diff-indistinguishability encoded as bit secrecy of diff_bit", goals)
        for direction in "CD":
            event = f"inj-event(Received{direction}("
            goal, = (g for g in goals if event in g)
            for requirement in (f"inj-event(Sent{direction}(id, keys, n, hdr, p))", "event(InstalledC(id, keys))",
                                "event(InstalledS(id, keys))", "event(endC(id, keys))", "event(endS(id, keys, i))"):
                self.assertIn(requirement, goal)
            affected = [c.parent for c in CONTROLS.values() if c.conclusions == (event,)]
            self.assertCountEqual(affected, traffic)

    def test_reviewed_denominators(self):
        counts = {group: len(items) for group, items in inventory().items()}
        self.assertEqual(counts, {"legacy-auth": 2, "legacy-keys": 8, "hybrid": 8,
                                  "schedule": 17, "records": 2, "cutover": 7, "traffic": 3})
        self.assertEqual(len(REQUIRED), 20)
        self.assertEqual(sum(counts[group] for group in REQUIRED.values()), 126)
        self.assertEqual(len(CONTROLS), 61)
        self.assertEqual({c.parent for c in CONTROLS.values()}, set(REQUIRED))
        for parent in (n for n in REQUIRED if n.startswith("upstream-")):
            references = [c for c in CONTROLS.values() if c.parent == parent]
            self.assertCountEqual([c.edits[0][0].split("(")[0] for c in references], ["event endS", "event endC"])
            for control in references:
                self.assertEqual(control.conclusions, ("inj-event(endC(",))
                self.assertIsNone(control.divergence)
        variants = {name for name in REQUIRED if name.startswith(("initial-", "rekey-"))}
        for parent in variants:
            agreement = [c.changed_terms for c in CONTROLS.values()
                         if c.parent == parent and c.conclusions == ("inj-event(endC(",)]
            self.assertCountEqual(agreement, [("accept",), ("issue",)])
        self.assertEqual({c.parent for c in CONTROLS.values() if not c.conclusions}, variants)
        self.assertEqual(Counter(c.parent for c in CONTROLS.values() if c.parent not in variants
                                 and not c.parent.startswith(("traffic-", "upstream-"))),
                         {"records": 2, "cutover": 6, "key-schedule": 13})
        self.assertEqual({c.divergence for c in CONTROLS.values() if not c.parent.startswith("upstream-")},
                         {"agreement", "transcript", "Install", "Rekey", "delivery.C", "delivery.D",
                          "Old", "switch", "New", "OldD", "switchD", "NewD"})
        schedule = {term for c in CONTROLS.values() if c.parent == "key-schedule" for term in c.changed_terms}
        self.assertTrue({f"new{x}" for x in "ABCDEF"} <= schedule)
        for epoch in ("initial", "new"):
            for direction in "CD":
                self.assertIn(epoch + direction + "2", schedule)
        self.assertEqual(CONTROLS["swapped-kexinit"].changed_terms, ("client-transcript", "server-transcript"))
        for control in CONTROLS.values():
            self.assertIn(control.parent, REQUIRED)

    def test_reviewed_bounds_cover_all_goals_and_retain_both_assumption_families(self):
        goals = {}
        for row in BOUNDS.read_text().splitlines()[1:]:
            case, names, bound = row.split("\t")
            for name in names.split():
                self.assertNotIn((case, name), goals)
                goals[case, name] = set(re.findall(r"\w+", bound))
        self.assertEqual(Counter(case for case, _ in goals),
                         Counter({case: len(inventory()[group]) for case, group in REQUIRED.items()}))
        for case, group in REQUIRED.items():
            if group != "traffic":
                continue
            for name, directions in (("diff_bit", "CD"), ("inj-event(ReceivedC)", "C"), ("inj-event(ReceivedD)", "D")):
                terms = goals[case, name]
                self.assertLessEqual({"Psign", "colH", "Pprf2", "Pintegrity", "NC", "NS"}, terms)
                self.assertEqual(terms & {"Pkemcca", "Pprf", "pPRF_ODH"},
                                 {"pPRF_ODH"} if case.endswith("odh") else {"Pkemcca", "Pprf"})
                self.assertEqual("Pprivacy" in terms, name == "diff_bit")
                for label in directions:
                    self.assertLessEqual({"NSend" + label, "NRead" + label}, terms)


class BindingTest(unittest.TestCase):
    def test_binding_inventory_and_witness_names(self):
        rows = list(bindings())
        self.assertEqual(Counter(row.group for row in rows),
                         {"hybrid": 19, "schedule": 19, "records": 6, "cutover": 16, "traffic": 6})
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
                verify_bindings(cases, {"captures": {suite + "/Accept": [] for suite in profiles()}})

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
    def test_shared_event_names_do_not_hide_different_exchange_values(self):
        key = Epoch("initial", ("K",), ("digest", "prefix", "K"), ("first",), ["endS", "endC", "Schedule"])
        live = Epoch(key.name, key.secret, key.digest, key.sid, ["endS", "endC"])
        compare_exchange("traffic", key, live)
        for field in ("secret", "digest", "sid"):
            with self.subTest(field=field), patch.object(live, field, ("other", "prefix")), self.assertRaises(Divergence):
                compare_exchange("traffic", key, live)

    def test_abstract_random_inputs_are_shared_only_within_the_selected_exchange(self):
        tree = ["oracle", "Get", [], ["new", ["bind", "cookie", []], "cookie",
                ["return", [["var", "cookie", []]], ["done"]]]]

        def sample(name, epoch):
            return Game(tree, name, {}, random_scope=(epoch, "kem")).call("Get")

        self.assertEqual(sample("keys", "initial"), sample("traffic", "initial"))
        self.assertNotEqual(sample("keys", "initial"), sample("traffic", "rekey"))

    def test_saved_summaries_require_the_actual_jvm_inputs_and_observations(self):
        profile, params = next(iter(profiles().items()))
        change = next(m for m in CHANGES if m.profile == profile)
        accept = profile + "/Accept"
        trace = {accept: ["initial.endS", "initial.endC"]}
        evidence = dict(trials={accept: expected("Accept")}, traces=trace,
                        captures={accept: expected("Accept", capture=True)}, capture_traces=trace,
                        controls={change.name: ["Divergence=" + change.divergence]})
        with tempfile.TemporaryDirectory() as directory, patch("report.profiles", return_value={profile: params}), \
                patch("report.SCENARIOS", ("Accept",)), patch("report.FLOWS", ("Accept",)), patch("report.CHANGES", [change]):
            build = Path(directory)
            for name, identifier, fault, key in (("client", accept, "-", "trials"), ("clean", accept, "-", "captures"),
                                                  ("mutants", change.name, change.fault, "controls")):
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
        accept = ("Accept", "AcceptRight", "PeerFirst", "PeerFirstRight")
        scenarios = (*accept, "BadSignature", "BadRekeySignature", "ChangedHost")
        models = {name: name for name in REQUIRED if not name.startswith("upstream-")}

        def traces(variants, trials):
            return {v + "/" + s: required_trace(s) for v in variants for s in trials}

        replay = {"models": models.copy(), "traces": traces(("odh", "kem", "kem-pq"), scenarios),
                  "blocked": list(map(list, stops())), "omitted": list(map(list, omissions()))}
        suites = profiles()
        evidence = {"traces": traces(suites, scenarios), "capture_traces": traces(suites, accept)}
        sets = [replay["traces"], evidence["traces"], evidence["capture_traces"]]

        def verify():
            verify_traces(replay, models, evidence, suites)

        def rejected(reason):
            with self.assertRaises(Divergence, msg=reason):
                verify()

        verify()
        for key, count in (("blocked", 103), ("omitted", 79)):
            checks = replay[key]
            self.assertEqual(len(set(map(tuple, checks))), count)
            last = checks.pop()
            rejected(f"missing {key} test")
            checks.append(last)
        self.assertEqual([len(group) for group in sets], [21, 63, 36])
        for scenario in scenarios:
            path = required_trace(scenario)
            if scenario in accept:
                self.assertEqual(len(path), 36)
                self.assertIn("initial.ReceiveNewKeysD", path)
                self.assertIn("rekey.InstalledS", path)
                direction = "D" if scenario.startswith("PeerFirst") else "C"
                self.assertEqual(path[10], f"initial.Sent.{direction}.0")
                choice = "right" if scenario.endswith("Right") else "left"
                self.assertIn(f"rekey.Delivered.D.1.{choice}.13", path)
            else:
                self.assertEqual(len(path), 3 if scenario == "BadSignature" else 21)
                cause = "pin" if scenario == "ChangedHost" else "signature"
                self.assertTrue(path[-1].endswith(".Rejected." + cause))
                self.assertNotIn("rekey.InstalledC", path)
            matching = [row for group in sets for key, row in group.items() if key.endswith("/" + scenario)]
            for i, event in enumerate(path):
                missing = path[:i] + path[i + 1:]
                for n, trace in enumerate(matching):
                    trace[:] = missing
                    rejected(f"missing {event} in trace {n}")
                    trace[:] = path[:i] + [event] + path[i:]
                    rejected(f"duplicate {event} in trace {n}")
                    if i:
                        trace[:] = path[:i - 1] + [event, path[i - 1]] + path[i + 1:]
                        rejected(f"reordered {event} in trace {n}")
                    trace[:] = path
                # Matching identities cannot compensate for a shared omission.
                for trace in matching:
                    trace[:] = missing
                rejected(f"shared omission of {event}")
                for trace in matching:
                    trace[:] = path
        verify()

    def test_every_declared_pair_and_refusal_is_required(self):
        kex = ("mlkem768x25519-sha256", "mlkem768nistp256-sha256", "mlkem1024nistp384-sha384")
        ciphers = ("aes128-gcm@openssh.com", "aes256-gcm@openssh.com", "chacha20-poly1305@openssh.com")
        suites = profiles()
        self.assertEqual(Counter((row[0], row[4]) for row in suites.values()), Counter(product(kex, ciphers)))
        self.assertEqual(len(set(SCENARIOS)), 12)
        for scenario in SCENARIOS:
            checks = expected(scenario)
            self.assertEqual(len(set(checks)), len(checks))
        self.assertEqual(sum(len(expected(s)) for s in SCENARIOS) * len(suites), 4779)

    def test_each_profile_must_detect_both_directions_in_each_epoch(self):
        required = []
        for profile, params in profiles().items():
            cipher = "chacha" if params[4].startswith("chacha") else "gcm"
            for epoch in ("initial", "rekey"):
                checks = {
                    "transcript": "transcript", "host-identity": "pin",
                    **{f"label-{label}": label for label in "ABCDEF"},
                    "expand-C": "C2", "expand-D": "D2",
                    "reset-send": "sendSequence", "reset-receive": "receiveSequence",
                    f"record-{cipher}-send": "encrypt", f"record-{cipher}-receive": "decrypt",
                }
                if epoch == "rekey":
                    checks["session-id"] = "sessionId"
                for site, check in checks.items():
                    required.append((profile, f"{epoch}.{site}", f"{epoch}.{check}"))
        self.assertEqual(Counter((m.profile, m.fault, m.divergence) for m in CHANGES), Counter(required))
        self.assertEqual(len({m.name for m in CHANGES}), 261)
        for control in CHANGES:
            self.assertIn(control.divergence, expected("Accept"))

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
