"""Check one closed set of JVM judgments, runtime observations and compiled controls."""

from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import tomllib
from zipfile import ZipFile

from mutations import compile_faults, controls as kotlin_controls
from jvm_extraction import decode, table
from vectors import inputs
from lean_checks import check_modules, lean_runner

SOURCE = Path(__file__).resolve().parent
BUILD = Path("build/bytecode").resolve()
GROUPS = {"Data": ("Flow", "Sftp"), "Ownership": ("Global", "Registry"), "Transport": ("Writer", "Keys")}


def inventory(slices):
    modules, strict, names = [], set(), set()
    all_modules = set()
    for group, module, raw, rest in table("proofs", 4):
        if module in all_modules:
            raise ValueError(f"Duplicate module {module}")
        all_modules.add(module)
        source = (SOURCE / f"{module}.lean").read_text()
        if group not in (*slices, "Shared"):
            continue
        modules.append(module)
        reviewed = set((raw + " " + rest).split()) - {"-"}
        declared = set(re.findall(r"^(?:@\[simp\] )?theorem (\w+)", source, re.MULTILINE))
        if declared != reviewed or re.search(r"\b(sorry|admit_axiom|axiom|native_decide|unsafe)\b", source):
            raise ValueError(f"Unchecked declaration in {module}: {declared ^ reviewed}")
        if module.endswith("Spec") and re.findall(r"^import (.*)$", source, re.MULTILINE) != ["Semantics"]:
            raise ValueError(f"Reference must be independent of decoded code: {module}")
        prefix = "" if group == "Shared" else group + "."
        strict.update(prefix + x for x in raw.split() if x != "-")
        names.update(prefix + x for x in reviewed)
    if {p.stem for p in SOURCE.glob("*.lean")} != all_modules:
        raise ValueError("Unreviewed Lean file")
    for family in slices:
        if not {family + ".histories", family + ".exactStep", family + ".preserves"} <= names:
            raise ValueError(f"Missing implementation or preservation theorem for {family}")
    return modules, strict, names


def audit(output, names, strict):
    found = set()
    for line in output.splitlines():
        match = re.fullmatch(
            r"'VM\.([\w.]+)' (?:does not depend on any axioms|depends on axioms: \[([^]]*)])", line
        )
        if not match:
            raise ValueError(f"Unexpected Lean output: {line}")
        theorem, axioms = match.groups()
        used = set(axioms.split(", ")) if axioms else set()
        if theorem in found or used - (set() if theorem in strict else {"propext", "Quot.sound"}):
            raise ValueError(f"Untrusted judgment: {line}")
        found.add(theorem)
    if not strict or found != names or not strict <= found:
        raise ValueError(f"Missing judgments: {found ^ names}")


# State the exact arithmetic discrepancy where only a number changes.
SCALARS = {
    "allocate": (1, 2),
    "boundRemotePacketSize": (32768, 32769),
    "sendChunkSize": (4, 8),
    "beginKex": (2, 3),
}


def control_proofs(witnesses):
    yield """import Compiled
import Faulty
import Samples

namespace VM
set_option maxRecDepth 8192
set_option maxHeartbeats 1600000

def differs (x y : Option Outcome) : Prop :=
  ∃ a b, x = some a ∧ y = some b ∧ a ≠ b

def amount : Outcome → Int
  | ⟨.returns (.i n),_⟩ | ⟨.returns (.l n),_⟩ | ⟨.returns (.integer (some n)),_⟩ => n
  | ⟨.done,[.put .keyExchanges (.i n)]⟩ => n
  | _ => 0
"""
    for name, vector in witnesses.items():
        key, *args = vector.split()
        if name != key or not name.isidentifier() or not args:
            raise ValueError(f"Invalid control vector {vector}")
        arguments = str(list(map(int, args)))
        yield f"""
theorem detects_{name} :
    differs (Sample.evaluate Compiled.{name} "{name}" {arguments})
      (Sample.evaluate Faulty.{name} "{name}" {arguments}) := by
  refine ⟨_,_,rfl,rfl,?_⟩
  intro same
"""
        if name in SCALARS:
            before, after = SCALARS[name]
            yield f"  exact (by decide : ({before} : Int) ≠ {after}) (congrArg amount same)\n"
        else:
            yield "  cases same\n"
    yield "\nend VM\n"


def require_observations(rows, text):
    result = {}
    for line in text.splitlines():
        observation = line.split("\t")
        if len(observation) != 4 or "BAD" in line or not observation[1] or observation[0] in result:
            raise ValueError(f"Invalid observation: {line}")
        result[observation[0]] = tuple(observation[1:])
    if not rows or list(result) != rows:
        raise ValueError("Missing, extra, duplicate or reordered observations")
    return result


def compare(actual, expected):
    if actual.keys() != expected.keys():
        raise ValueError("Unmatched observations")
    for row, value in expected.items():
        if actual[row] != value:
            raise ValueError(f"{row} returned {actual[row]}, expected {value}")


def interpreted(work, build, lean, programs, rows, module):
    script = f"import {module}\nimport Probe\nopen VM\ndef program : String → Option (List Op)\n"
    script += "".join(f'  | "{n}" => some {module}.{n}\n' for n in programs)
    script += "  | _ => none\ndef main : IO Unit := Sample.report program\n"
    file = work / f"Run{module}.lean"
    file.write_text(script)
    output = lean("--run", file.name, input="\n".join(rows) + "\n", stdout=subprocess.PIPE).stdout
    (build / f"{module}-lean.tsv").write_text(output)
    return require_observations(rows, output)


def hotspot(work, java, jar, runtime, rows):
    vectors = work / "vectors.txt"
    vectors.write_text("\n".join(rows) + "\n")
    observations = work / "hotspot.tsv"
    observations.unlink(missing_ok=True)
    entries = runtime.split(os.pathsep)
    cp = os.pathsep.join([str(work), str(jar), *entries[1:]])
    subprocess.run(
        [java, "-ea", "-cp", cp, "Probe", jar, SOURCE / "methods.tsv", vectors, observations],
        check=True,
        timeout=90,
    )
    return require_observations(rows, observations.read_text())


def control_groups(witnesses):
    # Keep callees clean when testing a caller. In particular, a bad pending
    # key handoff must be observed using the real PacketIO implementation.
    groups = defaultdict(dict)
    for _, name, owner, *_ in table("methods", 5):
        if name not in witnesses:
            continue
        group = (
            "driver"
            if owner == "client.SshConnectionKt"
            else "pending"
            if owner.startswith("client.Pending")
            else "leaf"
        )
        groups[group][witnesses[name]] = "org/connectbot/sshlib/" + owner.replace(".", "/") + ".class"
    if {vector for rows in groups.values() for vector in rows} != set(witnesses.values()):
        raise ValueError("Missing compiled controls")
    return groups


def isolated_controls(work, java, library, mutant, runtime, witnesses):
    result = {}
    for group, rows in control_groups(witnesses).items():
        overlay = work / (group + ".jar")
        classes = set(rows.values())
        with ZipFile(library) as src, ZipFile(mutant) as changed, ZipFile(overlay, "w") as out:
            for path in src.namelist():
                out.writestr(path, (changed if path in classes else src).read(path))
        result.update(hotspot(work, java, overlay, runtime, list(rows)))
    return result


def write_observations(path, result):
    path.write_text("".join("\t".join([row, *result[row]]) + "\n" for row in result))


# An independent sensitivity test of three trusted interpreter contracts.
# Each corrupted interpreter must produce one specific, well-formed outcome.
INTERPRETER = {
    "Data": (
        "stack := .i (int32 n) :: st",
        "stack := .i n :: st",
        "getId 4294967296",
        ("4294967296", "4294967296", ""),
    ),
    "Ownership": (
        ".call .complete [.obj n, payload]",
        ".call .complete [.obj (n+1), payload]",
        "settle 2 1 1",
        ("o1", "[2,3]/1/0", "complete/o2/o5@[2,3]/1/0"),
    ),
    "Transport": (
        "stack := bit b :: st, log := s.log ++ [.call .isActive",
        "stack := bit (!b) :: st, log := s.log ++ [.call .isActive",
        "selectable 0 0",
        ("0", "", "active,ready"),
    ),
}


def interpreter_control(work, group, actual, programs):
    before, after, row, expected = INTERPRETER[group]
    wrong = work / "different-interpreter"
    wrong.mkdir()
    source = (work / "Bytecode.lean").read_text()
    if source.count(before) != 1 or actual[row] == expected:
        raise ValueError(f"Stale interpreter control for {group}")
    (wrong / "Bytecode.lean").write_text(source.replace(before, after))
    for name in ("Compiled.lean", "Samples.lean", "Probe.lean"):
        shutil.copyfile(work / name, wrong / name)
    lean, _ = lean_runner(wrong)
    check_modules(wrong, lean, ["Bytecode", "Compiled", "Samples", "Probe"])
    outcome = interpreted(wrong, wrong, lean, programs, [row], "Compiled")
    compare(outcome, {row: expected})
    return outcome


def configured_lean_version():
    with (SOURCE.parents[3] / "mise.channel.toml").open("rb") as config:
        return tomllib.load(config)["tools"]["github:leanprover/lean4"]["version"].removeprefix("v")


def audit_reports(directory, group, digest):
    """Repeat the evidence checks using the reviewed vectors and judgments in this checkout."""
    build = Path(directory)
    slices = GROUPS[group]
    rows = inputs(slices)
    _, strict, names = inventory(slices)
    _, witnesses = kotlin_controls(slices)
    mutations = {"detects_" + name for name in witnesses}
    names.update(mutations)
    strict.update(mutations)
    _, _, row, expected = INTERPRETER[group]
    metadata = dict(
        group=group,
        slices=list(slices),
        lean=configured_lean_version(),
        jar=digest,
        methods=sorted(witnesses),
        judgments=sorted(names),
        controls=witnesses,
        observations=len(rows),
        interpreter=row,
    )
    if json.loads((build / "results.json").read_text()) != metadata:
        raise ValueError(f"Wrong bytecode result inventory: {group}")
    audit((build / "axioms.txt").read_text(), names, strict)
    observed = {}
    for prefix in ("Compiled", "Faulty"):
        jvm = (build / f"{prefix}-jvm.tsv").read_text()
        lean = (build / f"{prefix}-lean.tsv").read_text()
        # Mutants are executed in isolated JVMs by callee group.
        cases = (
            rows if prefix == "Compiled" else [v for batch in control_groups(witnesses).values() for v in batch]
        )
        observed[prefix] = require_observations(cases, jvm)
        compare(observed[prefix], require_observations(cases, lean))
    actual = observed["Compiled"]
    if any(actual[key] == value for key, value in observed["Faulty"].items()):
        raise ValueError(f"Silent compiled control: {group}")
    bad = require_observations([row], (build / "wrong-interpreter.tsv").read_text())
    if bad != {row: expected} or actual[row] == expected:
        raise ValueError(f"Missing interpreter divergence: {group}")


def check(group, java, compiler, runtime, main_classes, library):
    slices = GROUPS[group]
    modules, strict, names = inventory(slices)
    rows = inputs(slices)
    build = BUILD / group
    build.mkdir(parents=True, exist_ok=True)
    for file in ("summary.md", "results.json"):
        (build / file).unlink(missing_ok=True)
    entries = runtime.split(os.pathsep)
    if entries[0] != library or main_classes in entries:
        raise ValueError("Unexpected archive classpath")
    with tempfile.TemporaryDirectory(dir=build) as tmp, ThreadPoolExecutor(max_workers=1) as worker:
        work = Path(tmp)
        lean, version = lean_runner(work)
        packaged = work / "sshlib.jar"
        shutil.copyfile(library, packaged)
        runtime = os.pathsep.join([str(packaged), *entries[1:]])
        future = worker.submit(
            compile_faults, slices, work / "private", java, compiler, runtime, main_classes, packaged
        )
        javac = Path(java).with_name("javac")
        subprocess.run(
            [
                javac,
                "-proc:none",
                "-cp",
                runtime,
                "-d",
                work,
                SOURCE / "Decode.java",
                SOURCE / "Probe.java",
                SOURCE / "DecoderChecks.java",
            ],
            check=True,
            timeout=90,
        )
        subprocess.run([java, "-cp", work, "DecoderChecks", SOURCE], check=True, timeout=30)
        programs = decode(java, work, runtime, packaged, "Compiled")
        shutil.copyfile(work / "Compiled.lean", build / "Compiled.lean")
        for module in modules:
            filename = module + ".lean"
            shutil.copyfile(SOURCE / filename, work / filename)
        actual = hotspot(work, java, packaged, runtime, rows)
        write_observations(build / "Compiled-jvm.tsv", actual)
        # Check the source proofs from scratch while the controls compile.
        check_modules(work, lean, modules + ["Compiled"])
        compare(actual, interpreted(work, build, lean, programs, rows, "Compiled"))
        mutant, witnesses = future.result()
        changed = decode(java, work, runtime, mutant, "Faulty")
        if {n for n in programs if programs[n] != changed[n]} != witnesses.keys():
            raise ValueError("Private mutation changed the wrong set of decoded methods")
        (work / "Controls.lean").write_text("".join(control_proofs(witnesses)))
        for module in ("Faulty", "Controls"):
            lean("-o", module + ".olean", module + ".lean")
        controls = {"detects_" + name for name in witnesses}
        names.update(controls)
        strict.update(controls)
        script = "".join("import " + s + "\n" for s in (*slices, "Controls"))
        script += "".join("#print axioms VM." + n + "\n" for n in sorted(names))
        output = lean("--stdin", input=script, stdout=subprocess.PIPE).stdout
        (build / "axioms.txt").write_text(output)
        audit(output, names, strict)
        faulty = isolated_controls(work, java, packaged, mutant, runtime, witnesses)
        write_observations(build / "Faulty-jvm.tsv", faulty)
        compare(faulty, interpreted(work, build, lean, changed, list(faulty), "Faulty"))
        for row, result in faulty.items():
            if result == actual[row]:
                raise ValueError(f"Control did not change an observable effect: {row}")
        write_observations(build / "wrong-interpreter.tsv", interpreter_control(work, group, actual, programs))
        if packaged.read_bytes() != Path(library).read_bytes():
            raise ValueError("Archive changed during verification")
        digest = hashlib.sha256(packaged.read_bytes()).hexdigest()
    results = dict(
        group=group,
        slices=slices,
        lean=version,
        jar=digest,
        methods=sorted(witnesses),
        judgments=sorted(names),
        controls=witnesses,
        observations=len(rows),
        interpreter=INTERPRETER[group][2],
    )
    summary = (
        f"### JVM correspondence · {group}\n\n"
        f"Lean {version} checked {len(names)} judgments over {len(witnesses)} methods. "
        f"HotSpot agreed on {len(rows)} clean cases and all {len(faulty)} divergent controls.\n\n"
        f"Library SHA-256 `{digest}`\n"
    )
    (build / "summary.md").write_text(summary)
    (build / "results.json").write_text(json.dumps(results, indent=2) + "\n")
    audit_reports(build, group, digest)
    print(summary)


if __name__ == "__main__":
    if sys.argv[1] == "--audit":
        audit_reports(*sys.argv[2:])
    else:
        check(*sys.argv[1:])
