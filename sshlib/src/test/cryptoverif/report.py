"""Publish coverage only if the reviewed proof and implementation inventories agree."""
import json

from bindings import verify_bindings, verify_control_terms
from mutations import CHANGES
from proofs import BUILD, CONTROLS, SHA512, VERSION, inventory
from witnesses import BYTE_CHECKS, SCENARIOS, expected, profiles

REQUIRED = {
    "upstream-auth": "legacy-auth",
    "upstream-keys": "legacy-keys",
    **{f"{stage}-{variant}": "hybrid" for stage in ("upstream", "initial", "rekey")
       for variant in ("odh", "kem", "kem-pq")},
    "key-schedule": "schedule",
    "records": "records",
    "cutover": "cutover",
}


def audit(verdicts, observations):
    if (verdicts["version"], verdicts["sha512"]) != (VERSION, SHA512):
        raise ValueError("Evidence used a different CryptoVerif distribution")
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
    controls = verdicts["controls"]
    if len(controls) != len(CONTROLS) or {row["name"] for row in controls} != set(CONTROLS):
        raise ValueError("Missing or duplicate model control")
    for row in controls:
        control = CONTROLS[row["name"]]
        if row["goals"] != REQUIRED[control.parent] or row["library"] != "default":
            raise ValueError(f"Unexpected proof configuration for {row['name']}")
        required = goals[REQUIRED[control.parent]]
        lost = [next(item for item in required if match in item) for match in control.conclusions]
        if row["unproved"] != lost or row["proved"] != sorted(required - set(lost)):
            raise ValueError(f"Unexplained result for {row['name']}")
    wanted = {suite + "/" + scenario: expected(scenario) for suite in profiles() for scenario in SCENARIOS}
    if not wanted or observations["trials"] != wanted:
        raise ValueError("Incomplete client correspondence")
    if observations["captures"] != {suite: expected("Accept", capture=True) for suite in profiles()}:
        raise ValueError("Incomplete byte comparisons in private copies")
    if observations["controls"] != {m.name: ["Divergence=" + m.divergence] for m in CHANGES}:
        raise ValueError("Incomplete private Kotlin mutation evidence")
    return verify_bindings(cases, observations), verify_control_terms(controls)


def report():
    output = BUILD / "coverage.md"
    output.unlink(missing_ok=True)
    verdicts = json.loads((BUILD / "proofs.json").read_text())
    observations = json.loads((BUILD / "witnesses.json").read_text())
    links, mismatches = audit(verdicts, observations)
    suites = list(profiles())
    evidence = {"profiles": suites, "links": links, "controls": mismatches}
    (BUILD / "bindings.json").write_text(json.dumps(evidence, indent=2) + "\n")
    trials = observations["trials"]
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
        "", "The historical examples have reviewed warnings about variable and parameter reuse.", "",
        "| Kotlin profile | Scenarios | Matched observations |",
        "| --- | ---: | ---: |",
    ])
    for suite in suites:
        count = sum(len(trials[suite + "/" + scenario]) for scenario in SCENARIOS)
        rows.append(f"| {suite} | {len(SCENARIOS)} | {count} |")
    rows.extend([
        "", f"All {sum(map(len, trials.values()))} observations in {len(trials)} trials matched. "
        f"Private test copies also matched {len(suites) * 2 * len(BYTE_CHECKS.split())} byte comparisons.", "",
        f"All {len({item['binding'] for item in links})} reviewed process fragments matched the expanded "
        "models and had the required observations in every profile. This guards against drift. "
        "It does not transfer model theorems to Kotlin.", "",
        f"All {len(CONTROLS)} model controls matched their expected verdicts and changed terms. "
        "Swapping both peers' KEXINIT fields preserved all eight agreement and key judgments. "
        "The independent transcript checks rejected both permutations. "
        f"All {len(CHANGES)} Kotlin mutations produced the expected divergences.", "",
        "The SSH model is based on CryptoVerif under CeCILL-B. "
        "Copyright (C) ENS, CNRS, INRIA, MPI-SP, 2005-2026.", "",
    ])
    output.write_text("\n".join(rows))


if __name__ == "__main__":
    report()
