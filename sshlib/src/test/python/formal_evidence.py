"""Bind the verification groups to the two Maven archives built from this checkout.

CI downloads each artifact into a different directory. Never merge unvalidated
manifest paths into a checkout. The aggregate consumes data, not uploaded code.
"""

import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import uuid
from zipfile import ZipFile

from formal_coverage import CONFIGS, TESTS, suite_inventory, test_reports

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "cryptoverif"))
from report import audit_proofs, audit_witnesses, check_witness_inventory, join_reports

BUILD = Path("build")
ROOT = BUILD / "formal"
INPUT = ROOT / "inputs.json"
SHARDS = ROOT / "shards"
PREFIX = "formal-shard-"
MODULES = ("protocol", "sshlib")
BYTECODE = ("Data", "Ownership", "Transport")
HOSTILE = "SshClientStateMachineHostilePeer"
MODEL_PROFILES = ("Reference", "Comparisons", "Contracts")
REPLAYS = ("Traces", "Counterexamples", "System", "ChannelFlow", "Implementation")
TLA = {
    "TlaHostile": [HOSTILE + ".cfg"],
    "TlaModels": [n + ".cfg" for n in CONFIGS if n != HOSTILE] + [n + ".json" for n in MODEL_PROFILES],
    "TlaProgress": ["Progress.json", "Mutations.json"],
    "TlaKotlin": [n + ".json" for n in REPLAYS],
    "TlaCorrespondence": ["Correspondence.json"],
    "TlaExtended": ["Extended.json"],
}
REPORTS = {group: ["tla/evidence/" + name for name in files] for group, files in TLA.items()}
REPORTS["Channel"] = [
    "channel-refinement/" + f
    for f in (
        "Compiled.lean",
        "Kernel.lean",
        "axioms.txt",
        "summary.md",
        "expected.tsv",
        "observed.tsv",
        "interpreter.tsv",
        "jvm.tsv",
        "wrong-interpreter.tsv",
        "adapter-controls.tsv",
        "clean.tsv",
    )
]
REPORTS["CryptoProofs"] = [
    "cryptoverif/" + f for f in ("proofs.json", "terms.json", "observed.tsv", "observed-bounds.tsv")
]
REPORTS["CryptoKotlin"] = ["cryptoverif/witnesses.json"]
for family in BYTECODE:
    REPORTS[family] = [
        f"bytecode/{family}/{name}"
        for name in (
            "Compiled.lean",
            "axioms.txt",
            "summary.md",
            "results.json",
            "Compiled-lean.tsv",
            "Compiled-jvm.tsv",
            "Faulty-lean.tsv",
            "Faulty-jvm.tsv",
            "wrong-interpreter.tsv",
        )
    ]
MARKERS = (
    b"cbssh.mutation",
    b"ssh.fault",
    b"cbssh.channel.fault",
    b"cbssh.crypto.fault",
    b"org/connectbot/sshlib/client/verification/",
)
HEX = re.compile("[0-9a-f]{64}")


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Duplicate evidence key {key}")
        result[key] = value
    return result


def read(path):
    return json.loads(path.read_text(), object_pairs_hook=unique)


def version():
    values = re.findall(r"^version=(\S+)$", Path("../gradle.properties").read_text(), re.M)
    if len(values) != 1:
        raise ValueError("Expected one project version")
    return values[0]


def source():
    # Include work in progress in local runs. Do not enumerate unrelated
    # working files or consume untracked credentials.
    files = (
        subprocess.check_output(
            [
                "git",
                "ls-files",
                "-z",
                "--cached",
                "--others",
                "--exclude-standard",
                "--",
                "gradle",
                "gradle.properties",
                "gradlew",
                "settings.gradle.kts",
                "build.gradle.kts",
                "mise.toml",
                "mise.channel.toml",
                ".github/workflows/ci.yml",
                ".github/workflows/actions.lock",
                "protocol/build.gradle.kts",
                "protocol/src/main",
                "sshlib/build.gradle.kts",
                "sshlib/src/main",
                "sshlib/src/test",
            ],
            cwd="..",
        )
        .decode()
        .split("\0")
    )
    rows = []
    for name in sorted(set(files) - {""}):
        path = Path("..", name)
        if not path.is_file():
            raise ValueError(f"Missing input: {name}")
        rows.append((name, sha(path)))
    if not rows:
        raise ValueError("No verification source files")
    return hashlib.sha256(json.dumps(rows).encode()).hexdigest()


def revision():
    head = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    if not re.fullmatch("[0-9a-f]{40}", head) or os.getenv("GITHUB_SHA", head) != head:
        raise ValueError("Checkout does not match the triggering revision")
    return head


def validate_inputs(identity, run):
    if set(identity) != {"revision", "source", "run", "version", "jars"} or not run or identity["run"] != run:
        raise ValueError("Wrong verification run or input schema")
    if identity["revision"] != revision() or identity["version"] != version() or identity["source"] != source():
        raise ValueError("Stale verification source, version or revision")
    if set(identity["jars"]) != set(MODULES) or not all(
        isinstance(v, str) and HEX.fullmatch(v) for v in identity["jars"].values()
    ):
        raise ValueError("Expected SHA-256 for protocol and sshlib")


def inspect_jar(path, classes):
    with ZipFile(path) as jar:
        names = jar.namelist()
        if len(names) != len(set(names)) or not any(p.endswith(".class") for p in names):
            raise ValueError(f"Duplicate or missing entries in {path}")
        for name in names:
            if not name.endswith(".class"):
                continue
            if name in classes or name.startswith("META-INF/versions/") or ".." in Path(name).parts:
                raise ValueError(f"Ambiguous production class: {name}")
            data = jar.read(name)
            if any(marker in data for marker in MARKERS):
                raise ValueError(f"Verification marker in {name}")
            classes.add(name)


def archives(runtime, release):
    entries = [Path(name).resolve() for name in runtime.split(os.pathsep)]
    if len(entries) < 2:
        raise ValueError("Both Maven archives are required")
    jars = {"sshlib": entries[0], "protocol": entries[1]}
    classes = set()
    for module, path in jars.items():
        if path.name != f"{module}-{release}.jar" or entries.count(path) != 1:
            raise ValueError(f"Unexpected archive on classpath: {path.name}")
        inspect_jar(path, classes)
    for p in entries[2:]:
        if p.name == "main":
            raise ValueError(f"Loose main classes or resources: {p}")
        if p.is_dir():
            others = {str(f.relative_to(p)) for f in p.rglob("*.class")}
        elif p.is_file():
            with ZipFile(p) as dependency:
                others = set(dependency.namelist())
        else:
            continue  # Empty Gradle test output source set.
        overlap = classes & others
        if overlap:
            raise ValueError(f"Shadowed production class: {min(overlap)}")
    return {name: sha(p) for name, p in jars.items()}


def prepare(runtime):
    ROOT.mkdir(parents=True, exist_ok=True)
    INPUT.unlink(missing_ok=True)
    if SHARDS.exists():
        shutil.rmtree(SHARDS)
    release = version()
    run = os.getenv("GITHUB_RUN_ID") or ("local-" + uuid.uuid4().hex)
    identity = dict(
        revision=revision(), source=source(), run=run, version=release, jars=archives(runtime, release)
    )
    INPUT.write_text(json.dumps(identity, indent=2) + "\n")


def report_files(group, base):
    paths = set(REPORTS[group])
    if group == "TlaKotlin":
        for suite, names in suite_inventory().items():
            paths.update(test_reports(base, suite, names))
    return paths


def check_classpath(runtime):
    identity = read(INPUT)
    validate_inputs(identity, os.getenv("GITHUB_RUN_ID") or identity["run"])
    if identity["jars"] != archives(runtime, identity["version"]):
        raise ValueError("Archives changed during verification")
    return identity


def seal(group, runtime):
    identity = check_classpath(runtime)
    # Inspect raw logs on the producer. Never upload generated models,
    # verifier logs, private copies, packet data, or executable inputs.
    crypto = BUILD / "cryptoverif"
    if group == "CryptoProofs":
        terms = audit_proofs(read(crypto / "proofs.json"))
        (crypto / "terms.json").write_text(json.dumps(terms, indent=2) + "\n")
    if group == "CryptoKotlin":
        observations = read(crypto / "witnesses.json")
        audit_witnesses(crypto, observations)
        check_witness_inventory(observations)
    bundle = SHARDS / (PREFIX + group)
    bundle.mkdir(parents=True)
    reports = {}
    for name in sorted(report_files(group, BUILD)):
        file = BUILD / name
        if not file.is_file() or not file.stat().st_size:
            raise ValueError(f"Missing report: {name}")
        if file.stat().st_mtime_ns < INPUT.stat().st_mtime_ns:
            raise ValueError(f"Stale report: {name}")
        target = bundle / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(file, target)
        reports[name] = sha(target)
    receipt = dict(group=group, inputs=identity, reports=reports)
    (bundle / "receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")


def check_programs(receipts):
    kernel = receipts["Channel"]["reports"]["channel-refinement/Kernel.lean"]
    for group in BYTECODE:
        decoded = receipts[group]["reports"][f"bytecode/{group}/Compiled.lean"]
        if decoded != kernel:
            raise ValueError(f"Different JVM instruction lists in Channel and {group}")


def check_crypto(root, target):
    proofs = root / (PREFIX + "CryptoProofs") / "cryptoverif"
    kotlin = root / (PREFIX + "CryptoKotlin") / "cryptoverif"
    for suffix in ("", "-bounds"):
        reviewed = Path(f"src/test/cryptoverif/reviewed{suffix}.tsv")
        observed = proofs / f"observed{suffix}.tsv"
        if reviewed.read_bytes() != observed.read_bytes():
            raise ValueError(f"Unreviewed assumptions or bounds in {observed.name}")
    join_reports(
        read(proofs / "proofs.json"),
        read(proofs / "terms.json"),
        read(kotlin / "witnesses.json"),
        target / "cryptoverif",
    )


def check_extended(directory):
    extended = read(directory / "Extended.json")
    # Require the same obligations as the smaller runs and verify the actual
    # bounds in the rendered configuration, independently of each case name.
    expected = read(directory / "Traces.json")
    expected["overlap"] = expected["batch"]
    expected.update(read(directory / "Progress.json"))
    expected["reference-2"] = read(directory / "Reference.json")["reference-1"]
    comparisons = read(directory / "Comparisons.json")
    expected["SshComparison"] = expected["SshComparisonFull"] = comparisons["SshComparison"]
    expected["GlobalComparison"] = comparisons["GlobalComparison"]
    flow = read(directory / "ChannelFlow.json")["flow-inbound"]
    expected["flow-duplex"] = expected["flow-inbound-4"] = flow
    if set(expected) != set(extended):
        raise ValueError(f"Missing or extra extended cases: {set(expected) ^ set(extended)}")
    connection = dict(
        AdversaryOwnsHostKey="FALSE", EnableHostileEnvironment="FALSE", EnforceKexProofVerification="TRUE"
    )
    bounds = {
        "reference-2": dict(connection, MaxChannels="2"),
        "SshComparison": dict(connection, MaxChannels="2"),
        "SshComparisonFull": dict(connection, MaxChannels="1"),
        "GlobalComparison": dict(Capacity="3", AllowFailure="TRUE", StallReply="FALSE"),
        "flow-inbound-4": dict(MaxInputs="4", Direction='"Inbound"', Stall="FALSE"),
        "flow-duplex": dict(MaxInputs="2", Direction='"Duplex"', Stall="FALSE"),
    }
    for name, case in extended.items():
        view = ["ComparisonView"] if name == "SshComparison" else []
        constants = bounds.get(name)
        module = expected[name]["module"]
        if module in ("SshWriter", "SshRequests"):
            stall = "StallWriter" if module == "SshWriter" else "StallReply"
            constants = {
                "Capacity": "3",
                "AllowFailure": "TRUE" if name == module else "FALSE",
                stall: "TRUE" if name == module + "-stall" else "FALSE",
            }
        if module == "Recording":
            constants = {"Scenario": '"' + name.split("-")[0] + '"'}
        if not constants or case != dict(expected[name], view=view, constants=constants):
            raise ValueError(f"Changed extended check or bound: {name}")


def check_bundle(root, group, expected):
    bundle = root / (PREFIX + group)
    receipt = read(bundle / "receipt.json")
    if (
        set(receipt) != {"group", "inputs", "reports"}
        or receipt["group"] != group
        or receipt["inputs"] != expected
    ):
        raise ValueError(f"Mixed evidence in {group}")
    names = report_files(group, bundle)
    actual = {p.relative_to(bundle).as_posix() for p in bundle.rglob("*") if p.is_file()}
    if actual != names | {"receipt.json"} or set(receipt["reports"]) != names:
        raise ValueError(f"Incomplete or unexpected evidence: {group}")
    for name in names:
        file = bundle / name
        if not file.stat().st_size or file.is_symlink() or sha(file) != receipt["reports"][name]:
            raise ValueError(f"Altered evidence: {group}/{name}")
    # Re-derive every expected input and judgment in the checked-out
    # verifiers. Files under the downloaded bundle are data only.
    digest = expected["jars"]["sshlib"]
    if group in BYTECODE:
        directory = bundle / "bytecode" / group
        read(directory / "results.json")  # Reject duplicate fields before checking the values.
        subprocess.run(
            [sys.executable, "-B", "src/test/bytecode/verify.py", "--audit", directory, group, digest], check=True
        )
    if group == "Channel":
        subprocess.run(
            [
                sys.executable,
                "-B",
                "src/test/channel-refinement/verify.py",
                "--audit",
                bundle / "channel-refinement",
                digest,
            ],
            check=True,
        )
    return receipt


def aggregate(runtime=None, *, downloaded=False):
    target = ROOT / "aggregate"
    target.mkdir(parents=True, exist_ok=True)
    for report in ("verified.json", "summary.md", "cryptoverif/coverage.md", "cryptoverif/bindings.json"):
        (target / report).unlink(missing_ok=True)
    folders = {p.name for p in SHARDS.iterdir()}
    if folders != {PREFIX + group for group in REPORTS}:
        raise ValueError("Missing, duplicate or unexpected formal shards")
    if downloaded:
        identity = read(SHARDS / (PREFIX + "Channel") / "receipt.json")["inputs"]
        run = os.environ["GITHUB_RUN_ID"]
    else:
        identity = read(INPUT)
        run = os.getenv("GITHUB_RUN_ID") or identity["run"]
    validate_inputs(identity, run)
    if not downloaded and (not runtime or archives(runtime, identity["version"]) != identity["jars"]):
        raise ValueError("Local archives changed after verification")
    receipts = {g: check_bundle(SHARDS, g, identity) for g in REPORTS}
    check_programs(receipts)
    check_crypto(SHARDS, target)
    if downloaded:
        # Coverage reconstruction gets a fresh directory of validated inputs.
        # Do not copy arbitrary paths supplied by an artifact.
        for directory in ("tla/evidence", *(f"test-results/{s}" for s in TESTS)):
            if (BUILD / directory).exists():
                raise ValueError(f"Unexpected preexisting inputs: {directory}")
        for group in TLA:
            root = SHARDS / (PREFIX + group)
            for name in report_files(group, root):
                destination = BUILD / name
                destination.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(root / name, destination)
    else:
        for receipt in receipts.values():
            if any(sha(BUILD / path) != digest for path, digest in receipt["reports"].items()):
                raise ValueError("Local verification reports changed after the run")
    check_extended(BUILD / "tla/evidence")
    subprocess.run([sys.executable, "-B", "src/test/python/formal_coverage.py"], check=True)
    coverage = read(BUILD / "tla/coverage/coverage.json")
    if coverage["errors"]:
        raise ValueError("Unresolved formal coverage errors")
    lines = [
        "## Verified publication inputs",
        "",
        f"Revision `{identity['revision']}`",
        "",
        "| Module | SHA-256 |",
        "|---|---|",
    ]
    lines.extend(f"| {m} | `{identity['jars'][m]}` |" for m in MODULES)
    lines.extend(
        ["", f"All {len(receipts)} verification groups matched. The WebAuthn extension is outside this check.", ""]
    )
    (target / "summary.md").write_text("\n".join(lines))
    (target / "verified.json").write_text(json.dumps(dict(inputs=identity, receipts=receipts), indent=2) + "\n")
    if downloaded:
        with open(os.environ["GITHUB_OUTPUT"], "a") as out:
            for name in MODULES:
                print(f"{name}={identity['jars'][name]}", file=out)
    print("\n".join(lines))


if __name__ == "__main__":
    {
        "prepare": prepare,
        "classpath": check_classpath,
        "seal": seal,
        "aggregate": aggregate,
        "downloaded": lambda: aggregate(downloaded=True),
    }[sys.argv[1]](*sys.argv[2:])
