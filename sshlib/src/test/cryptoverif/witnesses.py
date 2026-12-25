"""Compare client observations against the independent cryptographic test peer."""
import json
import subprocess
import sys

from proofs import BUILD, SOURCE
from mutations import mutations, sources
from replay import EPOCHS, FLOWS, REFUSALS
from review import inputs_digest

# Reuse the isolated compiler used by TLA+ correspondence.
sys.path.insert(0, str(SOURCE.parent / "python"))
from kotlin_refinement import compile_sources

MAIN = "org.connectbot.sshlib.client.verification.CryptoVerifWitness"
SCENARIOS = (*FLOWS, "Short", "Long", "InvalidPoint", "BadSignature", "RejectHost",
             "ChangedHost", "BadRekeySignature", "RejectRekey",
             "ChangedSecondHost", "BadSecondRekeySignature", "RejectSecondRekey")
INPUTS = "transcript trust held proposals versions kexinit pin shares K H signature"
DERIVATION = "A B C C2 D D2 E F widths"
RECORDS = "encrypt decrypt header ciphertext tag direction order replay"
COUNTERS = "sendSequence receiveSequence"
ACTIVE = "activation strict sessionId retired clientData0 serverData0 clientData1 serverData1"
BYTE_CHECKS = "combinerBytes transcriptBytes installedA installedB installedC installedD"


def expected(scenario, capture=False):
    if scenario not in SCENARIOS:
        raise ValueError(f"Unknown scenario {scenario}")
    active = ACTIVE.replace("retired", f"retired {BYTE_CHECKS}") if capture else ACTIVE
    if scenario.startswith("PeerFirst"):
        for position in range(2):
            active = active.replace(f"clientData{position} serverData{position}", f"serverData{position} clientData{position}")
    before = f"{INPUTS} {DERIVATION} {RECORDS}"
    if scenario in {"Short", "Long", "InvalidPoint", "BadSignature"}:
        initial = "fixture protocolError untrusted noInstall disconnect"
    elif scenario == "RejectHost":
        initial = f"{before} rejected noInstall"
    else:
        initial = f"{before} {COUNTERS} connected {active}"
    result = [f"initial.{item}" for item in initial.split()]
    if scenario in {"Short", "Long", "InvalidPoint", "BadSignature", "RejectHost"}:
        return result
    for epoch in EPOCHS[1:]:
        stale = "stale" if epoch == "rekey" else "stale staleInitial"
        if scenario in REFUSALS and epoch == REFUSALS[scenario][0]:
            steps = "binding untrusted noInstall disconnect"
        elif (epoch, scenario) in {("rekey", "RejectRekey"), ("rekey2", "RejectSecondRekey")}:
            steps = f"{before} {stale} fresh rejected noInstall"
        else:
            steps = f"{before} {stale} fresh serverSwitch switch {COUNTERS} {active}"
        result.extend(f"{epoch}.{item}" for item in steps.split())
        if "noInstall" in steps.split():
            break
    return result


def profiles():
    result = {}
    for line in (SOURCE / "profiles.tsv").read_text().splitlines():
        if line.startswith("#"):
            continue
        name, *fields = line.split("\t")
        if name in result or fields in result.values() or len(fields) != 7:
            raise ValueError(f"Invalid or duplicate profile {name}")
        result[name] = fields
    return result


CHANGES = tuple(mutations(profiles()))


def compare(path, required, trace_ids=None):
    trace_ids = trace_ids or {}
    actual = {}
    traces = {}
    for row in path.read_text().splitlines():
        name, checks, *extra = row.split("\t")
        if name in actual:
            raise ValueError(f"Duplicate crypto witness {name}")
        if name in trace_ids:
            trace, = extra
            profile = trace_ids[name]
            if not trace or profile in traces:
                raise ValueError(f"Empty or duplicate crypto trace for {profile}")
            traces[profile] = trace.split(",")
        elif extra:
            raise ValueError(f"Unexpected crypto trace for {name}")
        actual[name] = checks.split(",")
    if set(actual) != set(required):
        raise ValueError(f"Unexpected or missing crypto witnesses {set(actual) ^ set(required)}")
    for name, want in required.items():
        if actual[name] != want:
            raise ValueError(f"{name} expected {want}, observed {actual[name]}")
    return actual, traces


def replay(java, runtime, name, trials, *, capture=False):
    suites = profiles()
    inputs, output = BUILD / f"{name}.inputs", BUILD / f"{name}.observations"
    output.unlink(missing_ok=True)
    required = {}
    trace_ids = {}
    with inputs.open("w") as stream:
        for identifier, suite, scenario, fault, wanted in trials:
            if identifier in required:
                raise ValueError(f"Duplicate crypto trial {identifier}")
            required[identifier] = wanted
            if fault == "-" and (scenario in FLOWS or scenario in REFUSALS):
                trace_ids[identifier] = identifier
            print(identifier, scenario, fault, *suites[suite], file=stream, sep="\t")
    with (BUILD / f"{name}.log").open("w") as log:
        args = [java, "-Xmx1g", "-cp", runtime, MAIN, inputs, output]
        if capture:
            args.append("capture")
        proc = subprocess.run(args, stdout=log, timeout=180)
        if proc.returncode:
            raise RuntimeError(f"{name} witness JVM exited with {proc.returncode}")
    return compare(output, required, trace_ids)


def run(java, compiler, runtime, main_classes):
    BUILD.mkdir(parents=True, exist_ok=True)
    result = BUILD / "witnesses.json"
    result.unlink(missing_ok=True)
    (BUILD / "coverage.md").unlink(missing_ok=True)
    (BUILD / "bindings.json").unlink(missing_ok=True)
    inputs = inputs_digest()
    trials = [(suite + "/" + scenario, suite, scenario, "-", expected(scenario))
              for suite in profiles() for scenario in SCENARIOS]
    baseline, traces = replay(java, runtime, "client", trials)
    print(f"Matched {sum(map(len, baseline.values()))} client observations in {len(baseline)} trials", flush=True)
    private = compile_sources(BUILD / "private", java, compiler, runtime, main_classes, sources())
    # Require the same private classes to pass without each selected fault.
    clean = [(f"{suite}/{scenario}", suite, scenario, "-", expected(scenario, capture=True))
             for suite in profiles() for scenario in FLOWS]
    captured, capture_traces = replay(java, private, "clean", clean, capture=True)
    print(f"Matched {len(captured) * len(EPOCHS) * len(BYTE_CHECKS.split())} private byte comparisons", flush=True)
    faults = [(m.name, m.profile, "Accept", m.fault, ["Divergence=" + m.divergence]) for m in CHANGES]
    detected, _ = replay(java, private, "mutants", faults)
    print(f"Detected {len(detected)} implementation controls at their required observations", flush=True)
    result.write_text(json.dumps({"inputs_sha256": inputs, "trials": baseline, "captures": captured, "controls": detected,
                                  "traces": traces, "capture_traces": capture_traces}, indent=2) + "\n")


if __name__ == "__main__":
    run(*sys.argv[1:])
