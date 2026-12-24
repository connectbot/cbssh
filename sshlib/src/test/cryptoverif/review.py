"""Require review of any change to a model, assumption or final probability bound."""
import difflib
import hashlib
from pathlib import Path
import re

REVIEW = Path(__file__).with_name("reviewed.tsv")
BOUNDS = Path(__file__).with_name("reviewed-bounds.tsv")
HEADER = ("# Case\tLibrary\tExpanded primitives and equivalences\tDeclared parameters and probabilities"
          "\tBound parameters\tModel SHA-256\tFinal results SHA-256")
BOUNDS_HEADER = "# Case\tQueries with this bound\tSymbolic probability bound"


def uncomment(model):
    while "(*" in model:
        model, removed = re.subn(r"\(\*(?:(?!\(\*|\*\)).)*\*\)", " ", model, flags=re.S)
        if not removed:
            raise ValueError("Unbalanced model comments")
    return model


def digest(text):
    return hashlib.sha256(text.encode()).hexdigest()


def inputs_digest(root=Path(__file__).resolve().parents[4]):
    """Keep a stale report from joining an old proof or JVM run to new sources."""
    patterns = (
        "sshlib/src/test/cryptoverif/*.py", "sshlib/src/test/cryptoverif/*.ml", "sshlib/src/test/cryptoverif/*.patch",
        "sshlib/src/test/cryptoverif/*.tsv", "sshlib/src/test/cryptoverif/*.ocv", "sshlib/src/test/python/kotlin_refinement.py",
        "sshlib/src/main/**/*.kt", "sshlib/src/main/**/*.java", "protocol/src/main/**/*.ksy",
        "sshlib/src/test/kotlin/**/*.kt", "sshlib/build.gradle.kts", "protocol/build.gradle.kts", "gradle/libs.versions.toml",
    )
    paths = {p for pattern in patterns for p in root.glob(pattern) if p.is_file()}
    return digest("\n".join(f"{p.relative_to(root)} {hashlib.sha256(p.read_bytes()).hexdigest()}"
                            for p in sorted(paths)))


def review_row(case, library, source, results):
    model = uncomment(source)
    primitives = re.findall(r"(?m)^\s*(?:expand|equiv)\s*\(?(\w+)", model)
    declarations = re.findall(r"(?m)^\s*(?:param|proba)\s+([\w'\s,]+)(?:\[[^]]+])?\.", model)
    parameters = set(re.findall(r"[\w']+", " ".join(declarations)))
    # The ROM macros introduce their own query budgets in the historical example.
    parameters.update(re.findall(r"expand\s+ROM_hash\w*\([^)]*,\s*(\w+)\s*\)", model))
    bounds = " ".join(line.partition(" up to probability ")[2] for line in results)
    used = parameters.intersection(re.findall(r"[\w']+", bounds))
    used.update(re.findall(r"\|\w+\|", bounds))
    # Keep the human-readable dependencies alongside exact fingerprints. Include
    # proof scripts and time_* definitions. Exclude timing and scheduling noise.
    return "\t".join([case, library, " ".join(primitives), " ".join(sorted(parameters)), " ".join(sorted(used)),
                      digest(" ".join(model.split())), digest("\n".join(sorted(results)))])


def query_name(goal):
    if goal == "diff-indistinguishability encoded as bit secrecy of diff_bit":
        return "diff_bit"
    if match := re.match(r"secrecy of (\w+)\b", goal):
        return match.group(1)
    if match := re.search(r"; ((?:inj-)?event)\((\w+)\(", goal):
        return f"{match.group(1)}({match.group(2)})"
    raise ValueError(f"Unrecognized probability query {goal}")


def bound_rows(case, results):
    """Group only identical expressions. Retain each query name and coefficient."""
    by_bound = {}
    queries, references, definitions = set(), set(), set()
    for line in results:
        if line.startswith("RESULT time_"):
            definition = re.fullmatch(r"RESULT (time_\d+) = (.+)", line)
            if not definition or definition[1] in definitions:
                raise ValueError(f"Unexpected or duplicate symbolic time in {case}")
            definitions.add(definition[1])
            continue
        if not line.startswith("RESULT Proved "):
            raise ValueError(f"Unexpected result in {case}")
        goal, marker, bound = line.removeprefix("RESULT Proved ").partition(" up to probability ")
        name = query_name(goal)
        if name in queries or (marker and not bound.strip()):
            raise ValueError(f"Duplicate query or empty bound for {case} {name}")
        queries.add(name)
        references.update(re.findall(r"\btime_\d+\b", bound))
        by_bound.setdefault(bound or "no probability term", []).append(name)
    if not queries or references != definitions:
        raise ValueError(f"Missing judgments or inconsistent symbolic times in {case}: {references ^ definitions}")
    return sorted("\t".join((case, " ".join(sorted(names)), expression))
                  for expression, names in by_bound.items())


def check_review(build, cases):
    lines = [HEADER]
    bounds = [BOUNDS_HEADER]
    diff_path = build / "review.diff"
    diff_path.unlink(missing_ok=True)
    for row in sorted(cases, key=lambda item: item["name"]):
        path = build / "proofs" / row["name"] / "model.ocv"
        lines.append(review_row(row["name"], row["library"], path.read_text(), row["results"]))
        bounds.extend(bound_rows(row["name"], row["results"]))
    changes = []
    for reference, filename, actual in ((REVIEW, "observed.tsv", lines), (BOUNDS, "observed-bounds.tsv", bounds)):
        observed = build / filename
        observed.write_text("\n".join(actual) + "\n")
        changes.extend(difflib.unified_diff(reference.read_text().splitlines(), actual,
                                            fromfile=reference.name, tofile=filename, n=0, lineterm=""))
    if changes:
        diff_path.write_text("\n".join(changes) + "\n")
        raise ValueError("Review the changed CryptoVerif models, assumptions and bounds\n" + "\n".join(changes))
