"""Require review of any change to a model, assumption or final probability bound."""
import difflib
import hashlib
from pathlib import Path
import re

REVIEW = Path(__file__).with_name("reviewed.tsv")
HEADER = "# Case\tLibrary\tExpanded primitives and equivalences\tBound parameters\tModel SHA-256\tFinal results SHA-256"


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
    declarations = re.findall(r"(?m)^\s*(?:param|proba)\s+([\w\s,]+)\.", model)
    parameters = set(re.findall(r"\w+", " ".join(declarations)))
    bounds = " ".join(line.partition(" up to probability ")[2] for line in results)
    used = sorted(parameters.intersection(re.findall(r"\w+", bounds)))
    # Keep the human-readable dependencies alongside exact fingerprints. Include
    # proof scripts and time_* definitions. Exclude timing and scheduling noise.
    return "\t".join([case, library, " ".join(primitives), " ".join(used),
                      digest(" ".join(model.split())), digest("\n".join(sorted(results)))])


def check_review(build, cases):
    lines = [HEADER]
    for row in sorted(cases, key=lambda item: item["name"]):
        path = build / "proofs" / row["name"] / "model.ocv"
        lines.append(review_row(row["name"], row["library"], path.read_text(), row["results"]))
    reviewed = REVIEW.read_text().splitlines()
    if lines != reviewed:
        actual = build / "observed.tsv"
        actual.write_text("\n".join(lines) + "\n")
        diff = difflib.unified_diff(reviewed, lines, fromfile=str(REVIEW), tofile=str(actual), n=0, lineterm="")
        raise ValueError("Review the changed CryptoVerif models, assumptions and bounds\n" + "\n".join(diff))
