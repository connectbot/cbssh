"""Extract the production methods, type-check every proof and audit its axioms."""

from concurrent.futures import ThreadPoolExecutor
import hashlib
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from zipfile import ZipFile

from adapters import FAULTS, check_adapters, compare, compile_adapters, detect, histories
from jvm_extraction import SOURCE as BYTECODE, decode
from lean_checks import check_modules, lean_runner
from differential import check_probe, compare as compare_jvm
from controls import CONTROLS, compile_controls, control_proofs

SOURCE = Path(__file__).resolve().parent
BUILD = Path("build/channel-refinement").resolve()
KERNEL = Path("src/main/kotlin/org/connectbot/sshlib/client/ChannelRequests.kt")
JVM_MODULES = ("Bytecode", "Semantics", "RegistrySpec", "RegistryMethods", "RegistrySafety", "Registry",
               "WriterSpec", "Writer", "KeysSpec", "KeyMethods", "Keys")
ACTORS = (
    "IndexBridge", "IndexEdits", "Pending", "ActorRegistration", "ActorScheduling", "ActorStep",
    "TheoremActors", "Arrival", "BufferedHistory",
)
MODULES = JVM_MODULES + ACTORS + ("Kernel", "ChannelSpec", "Jvm", "Compiled", "Refinement", "Scripts",
           "Composition", "Protocol", "Histories", "Safety", "Returns", "Publication",
           "ChannelRules", "Causality", "Wire", "WireHistory", "Ledger", "Projection",
           "Ownership", "Queue", "Replies", "Starts", "Exits", "Cancellation", "Shutdown",
           "Observable", "Stream", "Bindings", "Routing", "Implementation",
           "PacketHistory", "Decisions", "Failures",
           "Public", "Obligations", "Finality", "Retention", "Delivery", "Completion",
           "Theorem", "Controls")
METHODS = ("constructor", "session_guard", "pending_exact", "issued_owner", "admission", "issuance", "response",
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
    "Actors.number_injective", "Actors.lookup_map", "Actors.lookup_local", "Actors.lookup_peer",
    "Actors.local_agrees", "Actors.resolves", "Actors.erase_absent", "Actors.absent_pair",
    "Actors.admitted", "Actors.declined", "Actors.stale_unregister", "Actors.erase_entries",
    "Actors.unregistered", "Actors.disconnected", "Actors.reserve_exact", "Actors.unwind",
    "Actors.promoted", "Actors.promotion_matches_insert", "Actors.publish_link",
    "Actors.publication_refines", "Actors.mark_close", "Actors.resume_index", "Actors.index_follows",
    "Actors.owner_check", "Actors.writer_check", "Actors.chooses", "Actors.permitted", "Actors.key_step",
    "Actors.script_matches", "Actors.choice_matches", "Actors.progress", "Actors.step_exact",
    "Actors.starts_well", "Actors.well_at", "Actors.actors_total", "Actors.linked",
    "Actors.every_actor_execution", "Actors.finite_actor_execution",
    "Actors.recipient_exact", "Actors.issued_exact", "Actors.route_exact", "Actors.claim_once",
    "Actors.dispatch_owner", "Actors.read_exact", "Actors.reader_well", "Actors.reader_total",
    "Actors.buffered_execution", "Actors.buffered_prefix",
)
# Function extensionality and propositional rewriting in the outer proofs.
ALLOWED = {"propext", "Quot.sound"}


def replay(work, run_lean, java, private, runtime, main_classes, library):
    shutil.copyfile(SOURCE / "Scenarios.lean", work / "Scenarios.lean")
    expected = run_lean("--run", "Scenarios.lean", stdout=subprocess.PIPE).stdout.splitlines()
    (BUILD / "expected.tsv").write_text("\n".join(expected) + "\n")
    rows = [line.split("\t") for line in expected]
    return check_adapters(work, BUILD, java, private, runtime, main_classes, library, rows)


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


def audit_adapter_controls(groups, rows):
    for fault in FAULTS:
        expected = groups[fault.history]
        count = len(expected)
        case, rows = rows[:count], rows[count:]
        if any(not row or row[0] != fault.name for row in case):
            raise ValueError(f"Incorrect adapter control: {fault.name}")
        detect(fault, expected, [row[1:] for row in case])
    if rows:
        raise ValueError("Unexpected adapter observations")


def audit_reports(directory, digest):
    """Recheck public evidence without executing code from a downloaded bundle."""
    build = Path(directory)
    summary = (build / "summary.md").read_text()
    program = hashlib.sha256((build / "Compiled.lean").read_bytes()).hexdigest()
    if (f"Library JAR SHA-256 `{digest}`" not in summary or
            f"Extracted program SHA-256 `{program}`" not in summary):
        raise ValueError("Wrong channel proof archive or program")
    names = (*REQUIRED, *(f"detects_{c.name}" for c in CONTROLS))
    audit((build / "axioms.txt").read_text(), names)
    jvm = (build / "jvm.tsv").read_text()
    compare_jvm((build / "interpreter.tsv").read_text(), jvm)
    compare_jvm((build / "wrong-interpreter.tsv").read_text(), jvm, corrupted=True)

    def read_rows(name):
        return [line.split("\t") for line in (build / (name + ".tsv")).read_text().splitlines()]

    expected = read_rows("expected")
    groups = histories(expected)
    compare(expected, read_rows("observed"))
    compare(expected, read_rows("clean"))
    audit_adapter_controls(groups, read_rows("adapter-controls"))


def check(java, compiler, runtime, main_classes, library):
    BUILD.mkdir(parents=True, exist_ok=True)
    for file in ("summary.md", "Compiled.lean", "Kernel.lean", "axioms.txt", "expected.tsv", "observed.tsv",
                 "interpreter.tsv", "jvm.tsv", "wrong-interpreter.tsv", "clean.tsv", "adapter-controls.tsv",
                 "observed.log", "replay.log"):
        (BUILD / file).unlink(missing_ok=True)
    # Isolate imports so old .olean files cannot stand in for source proofs.
    with tempfile.TemporaryDirectory(dir=BUILD) as folder, ThreadPoolExecutor(max_workers=1) as pool:
        work = Path(folder)
        packaged = work / "sshlib.jar"
        shutil.copyfile(library, packaged)
        jar_digest = hashlib.sha256(packaged.read_bytes()).hexdigest()
        inputs = work / "packaged"
        for path, data in check_jar(main_classes, packaged).items():
            target = inputs / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        subprocess.run([Path(java).with_name("javac"), "-proc:none", "-d", work,
                        SOURCE / "Extract.java", BYTECODE / "Decode.java"], check=True, timeout=60)
        # Exactly the same VM.Compiled programs as the bytecode jobs. Keep
        # the generated file separate so the aggregate can compare it.
        decode(java, work, runtime, packaged, "Compiled")
        (work / "Compiled.lean").rename(work / "Kernel.lean")
        shutil.copyfile(work / "Kernel.lean", BUILD / "Kernel.lean")

        def extract(classes, *control):
            return subprocess.check_output(
                [java, "-cp", work, "Extract", classes, *control], text=True, timeout=30)

        instructions = extract(inputs)
        code = "import Jvm\nimport Kernel\nnamespace SSH.Jvm\ndef compiled : Programs where\n"
        code += instructions + "end SSH.Jvm\n"
        (work / "Compiled.lean").write_text(code)
        (BUILD / "Compiled.lean").write_text(code)
        classes = compile_controls(work, java, compiler, runtime, KERNEL.read_text())
        (work / "Controls.lean").write_text("".join(control_proofs(extract, classes)))

        run_lean, version = lean_runner(work)
        for module in MODULES:
            filename = module + ".lean"
            if module not in {"Compiled", "Kernel", "Controls"}:
                directory = BYTECODE if module in JVM_MODULES else SOURCE
                shutil.copyfile(directory / filename, work / filename)
        # The compiler emits isolated Kotlin copies while Lean checks the
        # immutable extracted code. No private classes enter the clean JVM.
        adapters = pool.submit(compile_adapters, work, java, compiler, runtime, main_classes)
        check_modules(work, run_lean, MODULES)
        names = (*REQUIRED, *(f"detects_{c.name}" for c in CONTROLS))
        script = "import BufferedHistory\nimport Controls\n"
        script += "".join(f"#print axioms SSH.{n}\n" for n in names)
        result = run_lean("--stdin", input=script, stdout=subprocess.PIPE)
        (BUILD / "axioms.txt").write_text(result.stdout)
        audit(result.stdout, names)
        cases = check_probe(work, BUILD, run_lean, java, runtime, main_classes, packaged)
        scenarios, steps = replay(work, run_lean, java, adapters.result(), runtime, main_classes, packaged)
        check_jar(main_classes, library)
        if hashlib.sha256(Path(library).read_bytes()).hexdigest() != jar_digest:
            raise ValueError("Library JAR changed during verification")

    digest = hashlib.sha256(code.encode()).hexdigest()
    summary = (
        f"### Channel requests · Lean {version}\n\n"
        f"Checked {len(REQUIRED)} judgments over the extracted JVM methods and the scheduling contract. "
        "The trace theorems cover every finite and infinite schedule under that contract. "
        "This includes registry publication, buffered replies, cancellation checkpoints, writer eligibility and key changes. "
        "The scheduling contract, runtime, map primitives, packet codec and transport remain assumptions.\n\n"
        f"Proved a normal, divergent result for each of {len(CONTROLS)} Kotlin mutations. "
        "The channel kernel simulation uses no axioms. The outer proofs allow only Lean's "
        "propositional extensionality and quotient soundness.\n\n"
        f"The interpreter and JVM matched on {cases} method inputs, including callback snapshots. "
        "The interpreter control reversed exactly the two same-session results.\n\n"
        f"The library JAR and a clean private build matched {scenarios} histories and {steps} observations each. "
        f"Detected all {len(FAULTS)} adapter mutations at their expected observations.\n\n"
        f"Library JAR SHA-256 `{jar_digest}`\n\n"
        f"Extracted program SHA-256 `{digest}`\n"
    )
    (BUILD / "summary.md").write_text(summary)
    audit_reports(BUILD, jar_digest)
    print(summary)


if __name__ == "__main__":
    if sys.argv[1] == "--audit":
        audit_reports(*sys.argv[2:])
    else:
        check(*sys.argv[1:])
