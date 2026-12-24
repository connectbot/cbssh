"""Publish coverage only if the reviewed proof and implementation inventories agree."""
import json

from bindings import verify_bindings, verify_control_terms
from proofs import BUILD, CONTROLS, SHA512, URL, VERSION, inventory, verify_run
from replay import FLOWS, REFUSALS, VARIANTS, verify_traces
from review import check_review, inputs_digest
from witnesses import BYTE_CHECKS, CHANGES, SCENARIOS, compare, expected, profiles

REQUIRED = {
    "upstream-auth": "legacy-auth",
    "upstream-keys": "legacy-keys",
    **{f"{stage}-{variant}": "hybrid" for stage in ("upstream", "initial", "rekey")
       for variant in ("odh", "kem", "kem-pq")},
    **{f"traffic-{stage}-{variant}": "traffic" for stage in ("initial", "rekey")
       for variant in ("odh", "kem", "kem-pq")},
    "key-schedule": "schedule",
    "records": "records",
    "cutover": "cutover",
}


def audit_witnesses(build, observations):
    """Reconstruct each JVM request from the inventory and recheck its original response."""
    suites = profiles()

    def check(name, trials, key, trace_key=None):
        requests, required, trace_ids = [], {}, {}
        for identifier, profile, scenario, fault, checks in trials:
            requests.append("\t".join([identifier, scenario, fault, *suites[profile]]))
            required[identifier] = checks
            if trace_key and (scenario in FLOWS or scenario in REFUSALS):
                trace_ids[identifier] = identifier
        actual = (build / f"{name}.inputs").read_text().splitlines()
        if not required or len(requests) != len(required) or actual != requests:
            raise ValueError(f"Unexpected JVM trial inputs for {name}")
        raw = compare(build / f"{name}.observations", required, trace_ids)
        if raw != (observations[key], observations[trace_key] if trace_key else {}):
            raise ValueError(f"Inconsistent JVM observations for {name}")

    ordinary = [(f"{suite}/{scenario}", suite, scenario, "-", expected(scenario))
                for suite in suites for scenario in SCENARIOS]
    private = [(f"{suite}/{scenario}", suite, scenario, "-", expected(scenario, capture=True))
               for suite in suites for scenario in FLOWS]
    mutants = [(m.name, m.profile, "Accept", m.fault, ["Divergence=" + m.divergence]) for m in CHANGES]
    check("client", ordinary, "trials", "traces")
    check("clean", private, "captures", "capture_traces")
    check("mutants", mutants, "controls")


def audit(verdicts, observations):
    if (verdicts["version"], verdicts["sha512"], verdicts["source"]) != (VERSION, SHA512, URL):
        raise ValueError("Evidence used a different CryptoVerif distribution")
    if not verdicts.get("inputs_sha256") == observations.get("inputs_sha256") == inputs_digest():
        raise ValueError("Stale CryptoVerif proof or Kotlin evidence. Rerun :sshlib:checkCryptoVerif")
    cases = verdicts["proofs"]
    goals = inventory()
    if len(cases) != len(REQUIRED) or {row["name"] for row in cases} != set(REQUIRED):
        raise ValueError("Missing, duplicate or unexpected CryptoVerif run")
    for row in cases:
        name = row["name"]
        lib = "pq" if name.endswith("-pq") else "default"
        required = REQUIRED[name]
        if (row["library"] != lib or row["goals"] != required or row["unproved"]
                or row["proved"] != sorted(goals[required])):
            raise ValueError(f"Incomplete proof evidence for {name}")
        verify_run(BUILD, row, goals[required])
    check_review(BUILD, cases)
    controls = verdicts["controls"]
    if len(controls) != len(CONTROLS) or {row["name"] for row in controls} != set(CONTROLS):
        raise ValueError("Missing or duplicate model control")
    for row in controls:
        control = CONTROLS[row["name"]]
        lib = "pq" if control.parent.endswith("-pq") else "default"
        if row["goals"] != REQUIRED[control.parent] or row["library"] != lib:
            raise ValueError(f"Unexpected proof configuration for {row['name']}")
        required = goals[REQUIRED[control.parent]]
        lost = []
        for match in control.conclusions:
            item, = (goal for goal in required if match in goal)
            lost.append(item)
        if row["unproved"] != lost or row["proved"] != sorted(required - set(lost)):
            raise ValueError(f"Unexplained result for {row['name']}")
        verify_run(BUILD, row, required)
        parent = BUILD / "proofs" / control.parent / "model.ocv"
        actual = BUILD / "proofs" / row["name"] / "model.ocv"
        if actual.read_text() != control.apply(row["name"], parent.read_text()):
            raise ValueError(f"Unexpected mutation in {row['name']}")
    audit_witnesses(BUILD, observations)
    project = {name: c for name, c in CONTROLS.items() if not c.parent.startswith("upstream-")}
    if verdicts["replay"]["divergences"] != {name: f"{c.parent}.{c.divergence}" for name, c in project.items()}:
        raise ValueError("Missing or unexpected model replay divergence")
    models = {row["name"]: row["model_sha256"] for row in cases + controls if not row["name"].startswith("upstream-")}
    verify_traces(verdicts["replay"], models, observations, profiles())
    return verify_bindings(cases, observations), verify_control_terms([row for row in controls if row["name"] in project])


def report():
    output = BUILD / "coverage.md"
    output.unlink(missing_ok=True)
    (BUILD / "bindings.json").unlink(missing_ok=True)
    verdicts = json.loads((BUILD / "proofs.json").read_text())
    observations = json.loads((BUILD / "witnesses.json").read_text())
    links, mismatches = audit(verdicts, observations)
    suites = list(profiles())
    evidence = {"profiles": suites, "links": links, "controls": mismatches}
    (BUILD / "bindings.json").write_text(json.dumps(evidence, indent=2) + "\n")
    trials = observations["trials"]
    traces = len(observations["traces"]) + len(observations["capture_traces"])
    total = sum(len(row["proved"]) for row in verdicts["proofs"])
    upstream = sum(len(row["proved"]) for row in verdicts["proofs"] if row["name"].startswith("upstream-"))
    rows = [
        f"## SSH verification with CryptoVerif {VERSION}", "",
        f"**{total} judgments passed** across {len(verdicts['proofs'])} runs. "
        f"{upstream} reproduce upstream examples and {total - upstream} cover the project models. "
        "Several runs check the same statements under different assumptions.", "",
        "The proofs are conditional on the documented primitive and protocol assumptions. "
        "Kotlin correspondence is bounded to the named test profiles.", "",
        "| Model run | Library | Proved | Warnings | Seconds |",
        "| --- | --- | ---: | ---: | ---: |",
    ]
    for row in verdicts["proofs"]:
        rows.append(f"| {row['name']} | {row['library']} | {len(row['proved'])} | "
                    f"{len(row['warnings'])} | {row['seconds']:.2f} |")
    rows.extend([
        "", f"All {total} query bounds and their symbolic time definitions match the reviewed baseline. "
        "See `observed.tsv` for the assumptions and `observed-bounds.tsv` for the exact expressions. "
        "The historical examples have reviewed warnings about variable and parameter reuse.", "",
        "| Kotlin profile | Scenarios | Matched observations |",
        "| --- | ---: | ---: |",
    ])
    for suite in suites:
        count = sum(len(trials[suite + "/" + scenario]) for scenario in SCENARIOS)
        rows.append(f"| {suite} | {len(SCENARIOS)} | {count} |")
    rows.extend([
        "", f"All {sum(map(len, trials.values()))} observations in {len(trials)} trials matched. "
        f"Private test copies also matched {len(observations['captures']) * 2 * len(BYTE_CHECKS.split())} byte comparisons.", "",
        f"Executed {len(verdicts['replay']['traces'])} bounded traces on the parsed project models "
        f"and rejected {len(verdicts['replay']['blocked'])} blocked paths and "
        f"{len(verdicts['replay']['omitted'])} missing events. All {traces} Kotlin traces matched "
        f"across {len(VARIANTS)} configurations ({traces * len(VARIANTS)} comparisons). "
        "These include accepted exchanges in both builds and refusal paths in the ordinary build.", "",
        f"All {len({item['binding'] for item in links})} reviewed process fragments matched the expanded "
        "models and had the required observations in every profile. This guards against drift. "
        "It does not transfer model theorems to Kotlin.", "",
        f"All {len(CONTROLS)} model controls matched their expected edits and verdicts. "
        f"The {len(mismatches)} project controls also produced the required replay divergences and changed terms. "
        "Swapping both peers' KEXINIT fields preserved the eight agreement and key judgments "
        "in each hybrid configuration. The independent transcript checks rejected both permutations. "
        f"All {len(CHANGES)} Kotlin mutations produced the expected divergences across both epochs and directions.", "",
        "The SSH model is based on CryptoVerif under CeCILL-B. "
        "Copyright (C) ENS, CNRS, INRIA, MPI-SP, 2005-2026.", "",
    ])
    output.write_text("\n".join(rows))


if __name__ == "__main__":
    report()
