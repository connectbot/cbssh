"""Reproduce upstream SSH results and verify the cbssh models with CryptoVerif."""
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, replace
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import time
import urllib.request

from replay import VARIANTS, verify_games
from review import check_review, inputs_digest

SOURCE = Path(__file__).resolve().parent
BUILD = SOURCE.parents[2] / "build" / "cryptoverif"
VERSION = "2.13"
# https://opam.ocaml.org/packages/cryptoverif/cryptoverif.2.13/
SHA512 = ("f05b70ff9ab72daf6d58fd598b89fcbf8415cf1adfd0c93be8f98c18364d7da1"
          "c968be0a42cba7e0b17081f0bf73dd0b1c291ebc6df4306e93008a4a57e5ac61")
URL = f"https://opam.ocaml.org/cache/sha512/{SHA512[:2]}/{SHA512}"


def archive():
    local = os.environ.get("CRYPTOVERIF_ARCHIVE")
    if local:
        data = Path(local).read_bytes()
    else:
        with urllib.request.urlopen(URL, timeout=60) as response:
            data = response.read()
    if hashlib.sha512(data).hexdigest() != SHA512:
        raise ValueError(f"CryptoVerif {VERSION} archive does not match the reviewed opam digest")
    return data


def build(directory):
    package = directory / "source.tar.gz"
    package.write_bytes(archive())
    with tarfile.open(package, "r:gz") as source:
        source.extractall(directory, filter="data")
    root = directory / f"cryptoverif{VERSION}"
    with (BUILD / "build.log").open("w") as log:
        subprocess.run(["./build"], cwd=root, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=180)
    ssh = root / "examples" / "pq-ssh"
    subprocess.run(["sh", "-e", "./prepare"], cwd=ssh, check=True, timeout=15)
    # Keep the original models intact. The patch targets the pinned template
    # with trailing whitespace stripped so it passes repository whitespace checks.
    original = (ssh / "ssh.m4.ocv").read_text()
    template = root / "rfc10042.m4.ocv"
    header, marker, body = original.partition("We  model in this file")
    if not marker:
        raise ValueError("Missing CryptoVerif SSH source header")
    template.write_text(header + marker + "".join(line.rstrip() + "\n" for line in body.splitlines()))
    subprocess.run(["patch", "--batch", "--fuzz=0", template, SOURCE / "rfc10042.patch"],
                   cwd=root, check=True, timeout=15)
    traffic = root / "traffic.m4.ocv"
    shutil.copyfile(template, traffic)
    subprocess.run(["patch", "--batch", "--fuzz=0", traffic, SOURCE / "traffic.patch"],
                   cwd=root, check=True, timeout=15)
    return root


@dataclass(frozen=True)
class Case:
    name: str
    model: Path
    goals: str
    library: str = "default"


def configurations(stem, model, group, method):
    yield Case(stem, model, group)
    if method == "KEM":
        yield Case(stem + "-pq", model, group, "pq")


def cases(root):
    legacy = root / "cv2OCaml" / "ssh"
    yield Case("upstream-auth", legacy / "ssh.ocv", "legacy-auth")
    yield Case("upstream-keys", legacy / "ssh-secrecy-key-indiff.ocv", "legacy-keys")
    for method, flag in (("ODH", "PRF_ODH"), ("KEM", "PRF_OKEM")):
        original = root / "examples" / "pq-ssh" / f"ssh.{method}.ocv"
        yield from configurations("upstream-" + method.lower(), original, "hybrid", method)
        for epoch in ("initial", "rekey"):
            flags = ["-D", flag] + (["-D", "REKEY"] if epoch == "rekey" else [])
            for group, prefix, template in (("hybrid", "", "rfc10042.m4.ocv"), ("traffic", "traffic-", "traffic.m4.ocv")):
                stem = prefix + epoch + "-" + method.lower()
                model = root / f"{stem}.ocv"
                with model.open("w") as out:
                    subprocess.run(["m4", *flags, template], cwd=root, stdout=out, check=True, timeout=15)
                yield from configurations(stem, model, group, method)
    yield Case("key-schedule", SOURCE / "key-schedule.ocv", "schedule")
    yield Case("records", SOURCE / "records.ocv", "records")
    yield Case("cutover", SOURCE / "cutover.ocv", "cutover")


# Require the exact changed terms and lost judgments. The two-sided field
# permutation deliberately preserves internal agreement, so all queries
# must still be proved and the independent format check must reject it.
@dataclass(frozen=True)
class Control:
    parent: str
    edits: tuple[tuple[str, str], ...]
    conclusions: tuple[str, ...]
    changed_terms: tuple[str, ...] = ()
    divergence: str | None = None

    def apply(self, name, source):
        for before, after in self.edits:
            if before == after or source.count(before) != 1:
                raise ValueError(f"Stale model control {name} at {before}")
            source = source.replace(before, after)
        return source

    def model(self, root, name, parent):
        path = root / f"{name}.ocv"
        path.write_text(self.apply(name, parent.model.read_text()))
        return replace(parent, name=name, model=path)


CONTROLS = {
    "wrong-agreement": Control(
        "initial-kem",
        (("event endC((sidC, HC),", "event endC((HC, sidC),"),),
        ("inj-event(endC(",), ("accept",), "agreement",
    ),
    "wrong-initial": Control(
        "key-schedule",
        (("event Schedule(i, sessionId, sessionId, initialAInput, initialBInput,",
          "event Schedule(i, sessionId, sessionId, initialBInput, initialAInput,"),),
        ("event(Schedule(",), ("initial-schedule",), "Install",
    ),
    "wrong-session": Control(
        "key-schedule",
        (("newAInput <- seed(current, A, sessionId);", "newAInput <- seed(current, A, current);"),),
        ("event(Schedule(",), ("newA",), "Rekey",
    ),
    "wrong-direction": Control(
        "records",
        (("event Delivered(i, C, mC, bC, pC);", "event Delivered(i, D, mC, bC, pC);"),),
        ("inj-event(Delivered(",), ("server-open",), "delivery.C",
    ),
    "wrong-client-direction": Control(
        "records",
        (("event Delivered(i, D, mD, bD, pD);", "event Delivered(i, C, mD, bD, pD);"),),
        ("inj-event(Delivered(",), ("client-open",), "delivery.D",
    ),
    "wrong-old": Control(
        "cutover",
        (("event ReadOld(i,b0,m0);", "event ReadOld(i,b0,newKeys);"),),
        ("inj-event(ReadOld(",), ("read-old",), "Old",
    ),
    "wrong-cutover": Control(
        "cutover",
        (("event SwitchRead(i, firstH, currentH);", "event SwitchRead(i, currentH, firstH);"),),
        ("inj-event(ReadNew(", "inj-event(SwitchRead("), ("receive-switch",), "switch",
    ),
    "wrong-new": Control(
        "cutover",
        (("event ReadNew(i, firstH, currentH, b1, m1);", "event ReadNew(i, firstH, currentH, b1, newKeys);"),),
        ("inj-event(ReadNew(",), ("read-new",), "New",
    ),
    "wrong-old-D": Control(
        "cutover", (("event ReadOldD(i,b0D,m0D);", "event ReadOldD(i,b0D,newKeys);"),),
        ("inj-event(ReadOldD(",), ("read-old-D",), "OldD",
    ),
    "wrong-cutover-D": Control(
        "cutover", (("event SwitchReadD(i, firstH, currentH);", "event SwitchReadD(i, currentH, firstH);"),),
        ("inj-event(ReadNewD(", "inj-event(SwitchReadD("), ("receive-switch-D",), "switchD",
    ),
    "wrong-new-D": Control(
        "cutover",
        (("event ReadNewD(i, firstH, currentH, b1D, m1D);", "event ReadNewD(i, firstH, currentH, b1D, newKeys);"),),
        ("inj-event(ReadNewD(",), ("read-new-D",), "NewD",
    ),
    "swapped-kexinit": Control(
        "initial-kem",
        (("exchange_prefix(idCC, idSC, initCC, initSC,", "exchange_prefix(idCC, idSC, initSC, initCC,"),
         ("exchange_prefix(idCS, idSS, initCS, initSS,", "exchange_prefix(idCS, idSS, initSS, initCS,")),
        (), ("client-transcript", "server-transcript"), "transcript",
    ),
}

# Alter a copy of each historical example. Keep the upstream runs intact
# and do not assign Kotlin observations to these reference configurations.
for example in ("auth", "keys", *VARIANTS):
    parent = f"upstream-{example}"
    for role in "CS":
        if example in ("auth", "keys"):
            prefix = f"event end{role}(idC{role}, idS{role}, "
            a, b = f"initC{role}", f"initS{role}"
        else:
            prefix = f"event end{role}(sid{role}, ("
            a, b = ("IVCC", "IVSC") if role == "C" else ("IVCS0", "IVSS0")
        CONTROLS[f"{parent}-wrong-{role}"] = Control(
            parent, ((f"{prefix}{a}, {b},", f"{prefix}{b}, {a},"),), ("inj-event(endC(",),
        )

for pair in ("CD", "EF"):
    a, b = pair
    CONTROLS["swapped-initial-" + pair] = Control(
        "key-schedule", ((f"initial{a}Input, initial{b}Input,", f"initial{b}Input, initial{a}Input,"),),
        ("event(Schedule(",), ("initial-schedule",), "Install",
    )
for label in "BCDEF":
    CONTROLS["wrong-session-" + label] = Control(
        "key-schedule", ((f"new{label}Input <- seed(current, {label}, sessionId);",
                          f"new{label}Input <- seed(current, {label}, current);"),),
        ("event(Schedule(",), ("new" + label,), "Rekey",
    )
for prefix, digest, step in (("initial", "sessionId", "Install"), ("new", "current", "Rekey")):
    for d, other in (("C", "D"), ("D", "C")):
        # Reusing the other direction's block also loses both individual
        # secrecy goals, since each goal makes the other block public.
        CONTROLS[f"wrong-extension-{prefix}-{d}"] = Control(
            "key-schedule", ((f"{prefix}{d}2Input <- extension({digest}, {prefix}{d});",
                              f"{prefix}{d}2Input <- extension({digest}, {prefix}{other});"),),
            (f"secrecy of {prefix}D2 ", f"secrecy of {prefix}C2 ", "event(Schedule("),
            (prefix + d + "2",), step,
        )

for stage in ("initial", "rekey"):
    for variant in VARIANTS:
        parent = f"{stage}-{variant}"
        for name in ("wrong-agreement", "swapped-kexinit"):
            if parent != CONTROLS[name].parent:
                CONTROLS[f"{name}-{parent}"] = replace(CONTROLS[name], parent=parent)
        CONTROLS[f"wrong-server-{parent}"] = Control(
            parent, (("event endS((sidS, HS),", "event endS((HS, sidS),"),),
            ("inj-event(endC(",), ("issue",), "agreement",
        )
        for d in "CD":
            # A single misreported delivery must lose only its own direction.
            CONTROLS[f"wrong-traffic-{parent}-{d}"] = Control(
                f"traffic-{parent}", ((f", m{d}, b{d}, p{d});", f", m{d}, b{d}, null_string);"),),
                (f"inj-event(Received{d}(",), (f"traffic-receive-{d}",), f"delivery.{d}",
            )


def inventory():
    required = defaultdict(set)
    for line in (SOURCE / "queries.tsv").read_text().splitlines():
        if line.startswith("#"):
            continue
        group, conclusion = line.split("\t")
        if not conclusion or conclusion in required[group]:
            raise ValueError(f"Empty or duplicate proof goal in {group}")
        required[group].add(conclusion)
    return dict(required)


def check_verdict(group, required, output, diagnostics, unproved=()):
    """Check complete final judgments, including quantifiers and public variables."""
    final = "RESULT Could not prove " + "; ".join(unproved) + "." if unproved else "All queries proved."
    if not required or not output.rstrip().endswith("\n" + final) or output.splitlines().count(final) != 1:
        raise ValueError(f"Unexpected final CryptoVerif verdict for {group}")
    required = required - set(unproved)
    proved = []
    for line in output.splitlines():
        if line.startswith("RESULT Proved "):
            proved.append(line.removeprefix("RESULT Proved ").partition(" up to probability ")[0])
        elif line.startswith("RESULT ") and line != final and not line.startswith("RESULT time_"):
            raise ValueError(f"Unexpected CryptoVerif verdict {line[:200]}")
    if Counter(proved) != Counter(required):
        raise ValueError(f"Proof set changed for {group}, missing {required - set(proved)}, "
                         f"unexpected {set(proved) - required}, duplicates {len(proved) - len(set(proved))}")

    # The immutable historical examples rebind identifiers and reuse bounds.
    # No diagnostic is allowed in the hybrid or project proofs.
    warnings = [line for line in diagnostics.splitlines() if line.startswith("Warning:")]
    allowed = {"legacy-auth": 14, "legacy-keys": 3}.get(group, 0)
    if (len(warnings) != allowed or len(diagnostics.splitlines()) != 2 * allowed
            or any(not line.startswith(("Warning: identifier ", "Warning: Foreach uses the same parameter "))
                   for line in warnings)):
        raise ValueError(f"Unexpected CryptoVerif diagnostics for {group}\n{diagnostics[:1000]}")
    return warnings


def read_verdict(work, group, required, unproved):
    output = (work / "proof.log").read_text()
    diagnostics = (work / "diagnostics.log").read_text()
    warnings = check_verdict(group, required, output, diagnostics, unproved)
    return warnings, [line for line in output.splitlines() if line.startswith("RESULT ")]


def verify_run(build, row, required):
    work = build / "proofs" / row["name"]
    if hashlib.sha256((work / "model.ocv").read_bytes()).hexdigest() != row["model_sha256"]:
        raise ValueError(f"Model digest changed for {row['name']}")
    actual = read_verdict(work, row["goals"], required, row["unproved"])
    if actual != (row["warnings"], row["results"]):
        raise ValueError(f"Inconsistent verifier evidence for {row['name']}")


def prove(root, case, required):
    started = time.monotonic()
    work = BUILD / "proofs" / case.name
    work.mkdir()
    model = work / "model.ocv"
    control = CONTROLS.get(case.name)
    unproved = []
    if control:
        for text in control.conclusions:
            goal, = (line for line in required if text in line)
            unproved.append(goal)
    shutil.copyfile(case.model, model)
    model_sha = hashlib.sha256(model.read_bytes()).hexdigest()
    flags = ["-lib", "pq"] if case.library == "pq" else []
    log = work / "proof.log"
    err = work / "diagnostics.log"
    with log.open("w") as out, err.open("w") as diagnostics:
        subprocess.run(["./cryptoverif", "-o", work, *flags, model],
                       cwd=root, stdout=out, stderr=diagnostics, check=True, timeout=240)
    if hashlib.sha256(model.read_bytes()).hexdigest() != model_sha:
        raise ValueError(f"Model changed during verification of {case.name}")
    try:
        warnings, results = read_verdict(work, case.goals, required, unproved)
    except ValueError as e:
        raise ValueError(f"{case.name}: {e}") from e
    seconds = round(time.monotonic() - started, 2)
    action = "matched expected verdicts" if control else f"proved {len(required)} queries"
    print(f"{case.name} {action} in {seconds}s", flush=True)
    return {
        "name": case.name, "library": case.library, "seconds": seconds,
        "model_sha256": model_sha,
        "goals": case.goals, "proved": sorted(required - set(unproved)), "warnings": warnings,
        "unproved": unproved, "results": results,
    }


def run():
    print("SSH key exchange proof based on CryptoVerif 2.13 (CeCILL-B)\n"
          "Copyright (C) ENS, CNRS, INRIA, MPI-SP, 2005-2026\n"
          "Adapted by ConnectBot contributors, 2026-12-24. "
          "See third_party/cryptoverif/README.md and LICENSE.", flush=True)
    BUILD.mkdir(parents=True, exist_ok=True)
    result = BUILD / "proofs.json"
    result.unlink(missing_ok=True)
    (BUILD / "coverage.md").unlink(missing_ok=True)
    (BUILD / "bindings.json").unlink(missing_ok=True)
    for artifact in ("observed.tsv", "observed-bounds.tsv", "review.diff"):
        (BUILD / artifact).unlink(missing_ok=True)
    inputs = inputs_digest()
    logs = BUILD / "proofs"
    if logs.exists():
        shutil.rmtree(logs)
    logs.mkdir()
    with tempfile.TemporaryDirectory(dir=BUILD) as directory:
        root = build(Path(directory))
        plan = list(cases(root))
        goals = inventory()
        if {case.goals for case in plan} != set(goals):
            raise ValueError("The proof plan and required query sets disagree")
        by_name = {case.name: case for case in plan}
        for name, control in CONTROLS.items():
            plan.append(control.model(root, name, by_name[control.parent]))
        project = {case.name: case for case in plan if not case.name.startswith("upstream-")}
        controls = {name: c for name, c in CONTROLS.items() if c.parent in project}
        # Submit the slowest games first. The reader and prover use separate
        # output directories and must independently identify the same models.
        order = sorted(plan, key=lambda c: (c.goals != "traffic", c.goals != "hybrid", "odh" not in c.name))
        with ThreadPoolExecutor(max_workers=min(4, os.cpu_count() or 1)) as pool:
            execution = pool.submit(verify_games, root, project, controls)
            futures = {case.name: pool.submit(prove, root, case, goals[case.goals]) for case in order}
            replay = execution.result()
            rows = [futures[case.name].result() for case in plan]
    positive = [row for row in rows if row["name"] not in CONTROLS]
    if replay["models"] != {r["name"]: r["model_sha256"] for r in rows if r["name"] in project}:
        raise ValueError("The models executed during replay differ from the proof inputs")
    check_review(BUILD, positive)
    result.write_text(json.dumps({"version": VERSION, "source": URL, "sha512": SHA512, "replay": replay,
                                  "proofs": positive, "inputs_sha256": inputs,
                                  "controls": [row for row in rows if row["name"] in CONTROLS]}, indent=2) + "\n")
    return rows


if __name__ == "__main__":
    run()
