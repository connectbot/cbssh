"""Extract the production methods, type-check every proof and audit its axioms."""

from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait
from graphlib import TopologicalSorter
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from zipfile import ZipFile

from adapters import FAULTS, check_adapters
from controls import CONTROLS, compile_controls, control_proofs

SOURCE = Path(__file__).resolve().parent
BUILD = Path("build/channel-refinement").resolve()
KERNEL = Path("src/main/kotlin/org/connectbot/sshlib/client/ChannelRequests.kt")
MODULES = ("ChannelSpec", "Jvm", "Compiled", "Refinement", "Scripts",
           "Composition", "Protocol", "Histories", "Safety", "Returns", "Publication",
           "ChannelRules", "Causality", "Wire", "WireHistory", "Ledger", "Projection",
           "Ownership", "Queue", "Replies", "Starts", "Exits", "Cancellation", "Shutdown",
           "Observable", "Stream", "Bindings", "Routing", "Implementation",
           "PacketHistory", "Decisions", "Failures",
           "Public", "Obligations", "Finality", "Retention", "Delivery", "Completion",
           "Theorem", "Controls")
METHODS = ("constructor", "session_guard", "admission", "issuance", "response",
           "teardown", "guarded_teardown", "incoming", "simulation")
REQUIRED = METHODS + (
    "composition", "step_refines", "finite_refinement",
    "infinite_refinement", "all_schedules", "request_names", "single_program", "reachable_valid",
    "requires_issued", "reply_bit", "winning_start", "no_second_start",
    "no_reply_preserves_slot", "shutdown_releases", "first_result", "prompt_cancel",
    "no_early_success", "settled_survives_shutdown",
    "return_boundary", "published", "allowed_result", "justified_success", "at_most_once",
    "observer_isolation", "writer_head", "routed_reply", "premature_reply",
    "peer_recipient", "shutdown_unpublishes", "retire_owed", "close_owed",
    "supported_step", "stable_call", "success_evidence", "wire_boundary", "successful_trace",
    "ledger_boundary", "Coherent.preserved", "reachable_ownership", "reply_ownership",
    "exit_boundary", "exit_once", "cancelled_before_selection", "shutdown_silent",
    "allocation_order", "created_before", "fifo_prefix", "authorized_packet",
    "no_repeated_grant", "public_packets", "local_refusal", "peer_decision",
    "failure_history", "final_result", "public_result", "public_exit", "peer_source",
    "public_history", "registry_consistent", "registered_session", "retired_session", "wire_addresses",
    "live_target", "missing_target", "dispatch_refines", "routed_step", "routed_execution",
    "finite_execution", "every_schedule",
    "slot_boundary", "slot_targets", "reachable_slots", "settlement_once", "one_accepted_program",
    "retention_step", "committed_delivery", "recorded_receipt", "recorded_decision", "peer_delivery",
    "finite_history", "every_execution",
)
# Function extensionality and propositional rewriting in the outer proofs.
ALLOWED = {"propext", "Quot.sound"}


def replay(work, run_lean, java, compiler, runtime, main_classes, library):
    shutil.copyfile(SOURCE / "Scenarios.lean", work / "Scenarios.lean")
    expected = run_lean("--run", "Scenarios.lean", stdout=subprocess.PIPE).stdout.splitlines()
    (BUILD / "expected.tsv").write_text("\n".join(expected) + "\n")
    rows = [line.split("\t") for line in expected]
    return check_adapters(work, BUILD, java, compiler, runtime, main_classes, library, rows)


def audit(output, names):
    if not names or len(names) != len(set(names)):
        raise ValueError("Empty or duplicate expected judgments")
    checked = set()
    for line in output.splitlines():
        match = re.fullmatch(
            r"'SSH\.([\w.]+)' (?:does not depend on any axioms|depends on axioms: \[([^]]*)])", line)
        if not match:
            raise ValueError(f"Unexpected axiom report: {line}")
        name, axioms = match.groups()
        used = set(axioms.split(", ")) if axioms else set()
        allowed = set() if name in METHODS or name.startswith("detects_") else ALLOWED
        if name in checked or used - allowed:
            raise ValueError(f"Untrusted or duplicate judgment: {line}")
        checked.add(name)
    if checked != set(names):
        raise ValueError(f"Missing or extra judgments: {set(names) ^ checked}")


def check_jar(main_classes, library):
    """Tie the instruction lists to the bytes packaged for library consumers."""
    inputs = {}
    with ZipFile(library) as jar:
        names = jar.namelist()
        for owner in ("ChannelRequests", "ChannelRequestsKt"):
            path = f"org/connectbot/sshlib/client/{owner}.class"
            if names.count(path) != 1 or any(n.endswith("/" + path) for n in names):
                raise ValueError(f"Missing, duplicate or version-specific class in library: {owner}")
            inputs[path] = jar.read(path)
            if inputs[path] != (Path(main_classes) / path).read_bytes():
                raise ValueError(f"Packaged {owner} differs from the proof input")
        for name in names:
            if name.endswith(".class") and b"cbssh.channel.fault" in jar.read(name):
                raise ValueError(f"Channel mutation selector in library: {name}")
    return inputs


def check_modules(work, run_lean, modules=MODULES):
    """Check two independent branches at a time. Only import checked artifacts."""
    graph = TopologicalSorter()
    for module in modules:
        source = (work / (module + ".lean")).read_text()
        dependencies = set(re.findall(r"^import\s+(.+)$", source, re.MULTILINE))
        if not dependencies.issubset(modules):
            raise ValueError(f"Unexpected import in {module}: {dependencies - set(modules)}")
        graph.add(module, *sorted(dependencies))
    graph.prepare()
    with ThreadPoolExecutor(max_workers=2) as workers:
        pending = {}
        while graph.is_active():
            for module in graph.get_ready():
                print(f"Checking {module}.lean", flush=True)
                task = workers.submit(run_lean, "-o", module + ".olean", module + ".lean")
                pending[task] = module
            done, _ = wait(pending, return_when=FIRST_COMPLETED)
            for task in done:
                task.result()
                graph.done(pending.pop(task))


def check(java, compiler, runtime, main_classes, library):
    BUILD.mkdir(parents=True, exist_ok=True)
    for file in ("summary.md", "Compiled.lean", "axioms.txt", "expected.tsv", "observed.tsv", "observed.log", "replay.log"):
        (BUILD / file).unlink(missing_ok=True)
    lean = shutil.which(os.environ.get("LEAN", "lean"))
    if not lean:
        raise SystemExit("Set LEAN to the Lean executable. See src/test/channel-refinement/README.md")
    version = subprocess.check_output([lean, "--short-version"], text=True).strip()
    print(f"Checking compiled channel requests with Lean {version}", flush=True)
    # Isolate imports so old .olean files cannot stand in for source proofs.
    with tempfile.TemporaryDirectory(dir=BUILD) as folder:
        work = Path(folder)
        packaged = work / "sshlib.jar"
        shutil.copyfile(library, packaged)
        jar_digest = hashlib.sha256(packaged.read_bytes()).hexdigest()
        inputs = work / "packaged"
        for path, data in check_jar(main_classes, packaged).items():
            target = inputs / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        subprocess.run([Path(java).with_name("javac"), "-d", work, SOURCE / "Extract.java"], check=True)

        def extract(classes, *control):
            return subprocess.check_output(
                [java, "-cp", work, "Extract", classes, *control], text=True, timeout=30)

        instructions = extract(inputs)
        code = "import Jvm\nnamespace SSH.Jvm\ndef compiled : Programs where\n"
        code += instructions + "end SSH.Jvm\n"
        (work / "Compiled.lean").write_text(code)
        (BUILD / "Compiled.lean").write_text(code)
        classes = compile_controls(work, java, compiler, runtime, KERNEL.read_text())
        (work / "Controls.lean").write_text("".join(control_proofs(extract, classes)))

        def run_lean(*args, **kwargs):
            return subprocess.run(
                [lean, "--trust=0", "-DwarningAsError=true", "-j", "2", *args],
                env={**os.environ, "LEAN_PATH": folder}, cwd=work, check=True, text=True,
                timeout=120, **kwargs)

        for module in MODULES:
            filename = module + ".lean"
            if module not in {"Compiled", "Controls"}:
                shutil.copyfile(SOURCE / filename, work / filename)
        check_modules(work, run_lean)
        names = (*REQUIRED, *(f"detects_{c.name}" for c in CONTROLS))
        script = "import Theorem\nimport Controls\n"
        script += "".join(f"#print axioms SSH.{n}\n" for n in names)
        result = run_lean("--stdin", input=script, stdout=subprocess.PIPE)
        (BUILD / "axioms.txt").write_text(result.stdout)
        audit(result.stdout, names)
        scenarios, steps = replay(work, run_lean, java, compiler, runtime, main_classes, packaged)
        check_jar(main_classes, library)
        if hashlib.sha256(Path(library).read_bytes()).hexdigest() != jar_digest:
            raise ValueError("Library JAR changed during verification")

    digest = hashlib.sha256(code.encode()).hexdigest()
    summary = (
        f"### Channel requests · Lean {version}\n\n"
        f"Checked {len(REQUIRED)} judgments over the extracted JVM methods and the scheduling contract. "
        "The trace theorems cover every finite and infinite schedule under that contract. "
        "The coroutine runtime, registry, packet codec and transport remain assumptions.\n\n"
        f"Proved a normal, divergent result for each of {len(CONTROLS)} Kotlin mutations. "
        "The bytecode simulation uses no axioms. The outer proofs allow only Lean's "
        "propositional extensionality and quotient soundness.\n\n"
        f"The library JAR and a clean private build matched {scenarios} histories and {steps} observations each. "
        f"Detected all {len(FAULTS)} adapter mutations at their expected observations.\n\n"
        f"Library JAR SHA-256 `{jar_digest}`\n\n"
        f"Extracted program SHA-256 `{digest}`\n"
    )
    (BUILD / "summary.md").write_text(summary)
    print(summary)


if __name__ == "__main__":
    check(*sys.argv[1:])
