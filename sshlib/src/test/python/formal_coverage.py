"""Join successful TLC profiles and Gradle XML with the reviewed critical requirements."""
import csv
import hashlib
import json
import os
import re
import subprocess
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

from correspondence_coverage import INVENTORY_WIDTH, coverage_lines, evaluate_plus

SOURCE = Path("src/test/resources/tla")
BUILD = Path("build/tla")
TEST_RESULTS = Path("build/test-results")
TESTS = ("formalKotlin", "recordSshTraces")
EVIDENCE = BUILD / "evidence"
REPORT = BUILD / "coverage"
PROFILES = ("Reference", "Comparisons", "Mutations", "Traces", "Implementation",
            "Progress", "Counterexamples", "System", "ChannelFlow", "Contracts", "Correspondence")
CONFIGS = ("SshClientStateMachine", "SshClientStateMachineHostilePeer",
           "SshClientStateMachineOnPath", "SftpClientStateMachine", "SshTerrapinStrict",
           "SshClientStateMachineUnsafeProof", "SshTerrapinNonStrict")
NEGATIVE = {"SshClientStateMachineUnsafeProof": "HostileKexReplyRequiresPossessionProof",
            "SshTerrapinNonStrict": "NoTerrapin"}


def load_cases():
    cases = {}
    for profile in PROFILES:
        # The runner publishes a single manifest after all workers and replays exit.
        # Never scan old result.log or trace.json files.
        results = json.loads((EVIDENCE / f"{profile}.json").read_text())
        if not results:
            raise ValueError(f"Empty evidence for {profile}")
        for name, case in results.items():
            cases[f"{profile}/{name}"] = case
    for module in CONFIGS:
        path = module + ".cfg"
        config = (EVIDENCE / path).read_text()
        if config != (SOURCE / path).read_text():
            raise ValueError(f"Unverified configuration {path}")
        cases[module] = dict(kind="control" if module in NEGATIVE else "model", module=module,
                             expected=NEGATIVE.get(module),
                             properties=re.findall(r"^(?:INVARIANT|PROPERTY) (\w+)", config, re.M))
    return cases


def passed_tests():
    passed, seen = set(), set()
    for task in TESTS:
        for xml in (TEST_RESULTS / task).glob("TEST-*.xml"):
            for test in ET.parse(xml).iter("testcase"):
                cls = test.attrib["classname"].rsplit(".", 1)[-1]
                name = test.attrib["name"].removesuffix("()")
                key = f"{cls}.{name}"
                if key in seen or any(test.find(tag) is not None for tag in ("error", "failure", "skipped")):
                    passed.discard(key)
                else:
                    passed.add(key)
                seen.add(key)
    return passed


def read_rows(text, fields):
    rows = {}
    for row in csv.reader(text.splitlines(), delimiter="\t"):
        if not row or row[0].startswith("#"):
            continue
        if len(row) != fields or row[0] in rows or not all(item.strip() for item in row):
            raise ValueError(f"Invalid or duplicate register row {row}")
        rows[row[0]] = row[1:]
    if not rows:
        raise ValueError("Empty register")
    return rows


def suite_inventory():
    required = {suite: {} for suite in TESTS}
    for name, (suite, minimum) in read_rows((SOURCE / "kotlin-suites.tsv").read_text(), 3).items():
        if (suite not in required or int(minimum) <= 0 or
                not re.fullmatch(r"org\.connectbot\.sshlib(?:\.\w+)*\.\w+Test", name)):
            raise ValueError(f"Invalid Kotlin suite: {name}")
        required[suite][name] = int(minimum)
    if not all(required.values()):
        raise ValueError("Empty Kotlin test suite")
    return required


def test_reports(base, suite, required):
    names = set()
    for xml in (base / "test-results" / suite).glob("TEST-*.xml"):
        root = ET.parse(xml).getroot()
        name = root.get("name", "")
        cases = root.findall("testcase")
        if (
            xml.name != f"TEST-{name}.xml"
            or root.tag != "testsuite"
            or any(node.text for tag in ("system-out", "system-err") for node in root.iter(tag))
            or name not in required
            or name in names
            # Parameterized methods can share display names within a class.
            or len(cases) < required[name]
            or int(root.get("tests", 0)) != len(cases)
            or any(root.get(n) != "0" for n in ("skipped", "failures", "errors"))
            or any(
                t.get("classname") != name
                or not t.get("name")
                or any(t.find(tag) is not None for tag in ("failure", "error", "skipped"))
                for t in cases
            )
        ):
            raise ValueError(f"Incomplete or unsuccessful Kotlin suite: {xml.name}")
        names.add(name)
        yield xml.relative_to(base).as_posix()
    if names != required.keys():
        raise ValueError(f"Missing or unexpected suites for {suite}: {names ^ required.keys()}")


def base_text(base, name):
    if not re.fullmatch("[0-9a-f]{40}", base):
        raise ValueError("Expected a base commit SHA")
    path = f"sshlib/{SOURCE}/{name}"
    # Fail on missing Git history. A previous release may predate this gate.
    if not subprocess.check_output(["git", "ls-tree", "--full-tree", base, path], text=True):
        return None
    return subprocess.check_output(["git", "show", f"{base}:{path}"], text=True)


def regressions(previous, current, explanations):
    errors = []
    for key, old in previous.items():
        if current.get(key) == old:
            continue
        # Pin the rationale to this particular change, including the replacement.
        change = json.dumps([key, old, current.get(key)], ensure_ascii=False)
        digest = hashlib.sha256(change.encode()).hexdigest()
        if not explanations.get(digest, "").strip():
            errors.append(f"Unexplained change to {key} ({digest})")
    return errors


def grade(row, cases, tests):
    source, claim, models, witnesses, controls, positive, negative = row
    missing = []
    level = 4
    for ref in models.split(";"):
        case, _, prop = ref.partition(".")
        result = cases.get(case, {})
        if result.get("kind") != "model" or prop not in " ".join(result.get("properties", [])).split():
            missing.append(ref)
            level = 0
    for expected, refs in (("witness", witnesses), ("control", controls)):
        for ref in refs.split(";"):
            result = cases.get(ref, {})
            # Successful Kotlin recordings reaching the specified endpoint are
            # also concrete witnesses. A generic model success is insufficient.
            recording = ref.startswith(("Traces/", "Implementation/", "ChannelFlow/")) and (
                result.get("module") in {"Recording", "Correspondence", "FlowRecording"})
            if result.get("kind") != expected and not (
                    expected == "witness" and recording and result.get("kind") == "model"):
                missing.append(ref)
                level = min(level, 2)
    if set(positive.split(";")) & set(negative.split(";")):
        missing.append("distinct positive and adverse tests")
        level = min(level, 3)
    for ref in positive.split(";") + negative.split(";"):
        if ref not in tests:
            missing.append(ref)
            level = min(level, 3)
    return dict(source=source, requirement=claim, level=level, missing=missing,
                models=models, witnesses=witnesses, controls=controls, positive=positive, negative=negative)


def control_map(cases):
    return {key: [case["module"], case["expected"]] for key, case in cases.items()
            if case["kind"] == "control"}


def evaluate(requirements, controls, cases, tests):
    observed = control_map(cases)
    errors = []
    for name in sorted(controls.keys() | observed.keys()):
        if controls.get(name) != observed.get(name):
            errors.append(f"Control {name} expected {controls.get(name)}, observed {observed.get(name)}")
    verified = {name: case for name, case in cases.items()
                if case["kind"] != "control" or observed[name] == controls.get(name)}
    rows = {key: grade(row, verified, tests) for key, row in requirements.items()}
    mapped = {ref for row in rows.values() for ref in row["models"].split(";")}
    for module in ("SshClientStateMachine", "SftpClientStateMachine"):
        if module in cases:
            profiles = [module]
            if module == "SshClientStateMachine":
                profiles.extend(["SshClientStateMachineHostilePeer", "SshClientStateMachineOnPath"])
            for prop in sorted(set(cases[module]["properties"]) - {"TypeOK"}):
                if not any(f"{profile}.{prop}" in mapped for profile in profiles):
                    errors.append(f"Unregistered baseline property {module}.{prop}")
    for key, row in rows.items():
        if row["level"] != 4:
            errors.append(f"{key} missing {row['missing']}")
    return rows, errors


def main():
    cases = load_cases()
    for suite, minimums in suite_inventory().items():
        list(test_reports(TEST_RESULTS.parent, suite, minimums))
    tests = passed_tests()
    requirements = read_rows((SOURCE / "requirements.tsv").read_text(), 8)
    controls = read_rows((SOURCE / "controls.tsv").read_text(), 3)
    rows, errors = evaluate(requirements, controls, cases, tests)
    inventory = read_rows((SOURCE / "correspondence.tsv").read_text(), INVENTORY_WIDTH)
    links = read_rows((SOURCE / "correspondence-requirements.tsv").read_text(), 3)
    mutations = read_rows((SOURCE / "correspondence-mutations.tsv").read_text(), 5)
    transitions = read_rows((SOURCE / "kotlin-transitions.tsv").read_text(), 2)
    plus, correspondence_errors = evaluate_plus(rows, cases, inventory, links, mutations, controls, transitions)
    errors.extend(correspondence_errors)
    for test in ("SshStateMachineFormalModelTest.checked in TLA model matches KStateMachine declaration",
                 "SftpStateMachineTest.generated TLA file matches rendered model"):
        if test not in tests:
            errors.append(f"Missing generator check {test}")
    base = os.environ.get("FORMAL_BASE")
    unexplained = []
    compared = []
    if base and base != "0" * 40:
        changes = (SOURCE / "coverage-changes.tsv").read_text().splitlines()
        explanations = dict(line.split("\t", 1) for line in changes if line and not line.startswith("#"))
        for name, current, width in (
                ("requirements.tsv", requirements, 8), ("controls.tsv", controls, 3),
                ("correspondence.tsv", inventory, INVENTORY_WIDTH), ("correspondence-requirements.tsv", links, 3),
                ("correspondence-mutations.tsv", mutations, 5), ("kotlin-transitions.tsv", transitions, 2),
                ("kotlin-suites.tsv", read_rows((SOURCE / "kotlin-suites.tsv").read_text(), 3), 3)):
            old = base_text(base, name)
            if old is not None:
                compared.append(name)
                unexplained.extend(regressions(read_rows(old, width), current, explanations))
    errors.extend(unexplained)
    covered = sum(row["level"] == 4 for row in rows.values())
    observed = control_map(cases)
    detected = sum(observed.get(k) == v for k, v in controls.items())
    snapshots = {k: v for k, v in controls.items() if k.startswith("Implementation/")}
    kotlin_count = len(snapshots) + plus["mutations"]
    kotlin_detected = sum(observed.get(k) == v for k, v in snapshots.items()) + plus["detected"]
    want, got = plus["declared"], plus["covered"]

    def metric(name):
        return f"{got.get(name, 0)}/{want.get(name, 0)}"

    summary = (f"{covered}/{len(rows)} critical requirements at L4, {plus['l4plus']}/{len(rows)} at L4+. "
               f"{detected}/{len(controls)} curated control runs detected, including "
               f"{kotlin_detected}/{kotlin_count} Kotlin implementation mutations. "
               f"{metric('schedules')} bounded programs including {metric('continuation_schedules')} "
               f"coroutine schedules and {metric('choices')} runnable choices, "
               f"{metric('menu_edges')} machine command cases, "
               f"{metric('transitions')} transitions and {metric('effects')} observable effects matched. "
               f"{metric('silent')} silent steps checked. "
               f"{metric('kotlin_transitions')} Kotlin transitions fired and {metric('starts')} initial states matched. "
               + ("Incomplete divergence data." if plus["divergences"] is None else
                  f"{plus['divergences']} Kotlin–TLA+ divergences on unmodified replays."))
    if not base or base == "0" * 40:
        comparison = "No comparison revision supplied."
    elif not compared:
        comparison = f"Initial register. Base {base[:12]} predates coverage tracking."
    else:
        comparison = f"Compared {', '.join(compared)} with {base[:12]}. {len(unexplained)} unexplained changes."
    report = ["## Formal verification coverage", "", summary, "", comparison, "",
              "Bounded client contracts and Kotlin executions. See PROOF_STRATEGY.md for scope.",
              "", *coverage_lines(plus), "", "### Critical requirements", "",
              "| ID | Requirement | Evidence | Replay families |", "|---|---|---|---|"]
    for key, row in rows.items():
        grade_label = "L4+" if row["l4plus"] else f"L{row['level']}"
        report.append(f"| {key} | {row['requirement']} | {grade_label} | {', '.join(row['families'])} |")
    report.extend(["", *["- " + error for error in errors]])
    REPORT.mkdir(parents=True, exist_ok=True)
    (REPORT / "coverage.md").write_text("\n".join(report) + "\n")
    (REPORT / "coverage.json").write_text(json.dumps(
        dict(summary=summary, requirements=rows, cases=cases, errors=errors, base=base, correspondence=plus,
             totals=dict(requirements=len(rows), l4=covered, l4plus=plus['l4plus'], controls=len(controls), detected=detected,
                         implementation_mutations=kotlin_count, implementation_detected=kotlin_detected,
                         cases=Counter(case["kind"] for case in cases.values())),
             compared=compared, unexplained=unexplained if compared else None), indent=2) + "\n")
    print(summary, flush=True)
    if errors:
        raise SystemExit("\n".join(errors))


if __name__ == "__main__":
    main()
