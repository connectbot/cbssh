"""Link reviewed process fragments to profile observations. This is a syntactic drift check."""
from dataclasses import dataclass
import hashlib
import re

from proofs import BUILD, CONTROLS, SOURCE
from review import uncomment
from replay import FLOWS
from witnesses import BYTE_CHECKS, profiles

EPOCHS = ("initial", "rekey")


@dataclass(frozen=True)
class Binding:
    name: str
    group: str
    epochs: tuple[str, ...]
    observations: tuple[str, ...]
    term: str


def bindings():
    names = set()
    for line in (SOURCE / "bindings.tsv").read_text().splitlines():
        if line.startswith("#"):
            continue
        name, group, stage, checks, term = line.split("\t")
        if (not name or name in names or group not in {"hybrid", "schedule", "records", "cutover", "traffic"}
                or stage not in (*EPOCHS, "both") or not checks.split() or not term.strip()):
            raise ValueError(f"Invalid or duplicate process binding {name}")
        names.add(name)
        yield Binding(name, group, EPOCHS if stage == "both" else (stage,), tuple(checks.split()), term)


def tokens(text):
    return " " + " ".join(re.findall(r"[a-zA-Z0-9_']+|\S", text)) + " "


def matches_once(body, term):
    # Adjacent fragments share the space separating their tokens. str.count
    # skips such overlapping matches, so look again from the next character.
    needle = tokens(term)
    first = body.find(needle)
    return first >= 0 and body.find(needle, first + 1) == -1


def process(model, group):
    # Ignore comments (including nested comments), queries and proof scripts.
    model = uncomment(model)
    start = r"^letfun\s+combine\b" if group in {"hybrid", "traffic"} else r"^process\b"
    match, = re.finditer(start, model, flags=re.M)
    return tokens(model[match.start():])


def read_model(row):
    raw = (BUILD / "proofs" / row["name"] / "model.ocv").read_bytes()
    if hashlib.sha256(raw).hexdigest() != row["model_sha256"]:
        raise ValueError(f"Model changed after proof for {row['name']}")
    return process(raw.decode(), row["goals"])


def applies(binding, name, group, epoch):
    if group == "traffic":
        # The live games must retain every reviewed handshake fragment.
        return binding.group in {"hybrid", "traffic"} and name.startswith("traffic-" + epoch + "-")
    return group == binding.group and (group != "hybrid" or name.startswith(epoch + "-"))


def verify_control_terms(controls):
    mismatches = {}
    for row in controls:
        name = row["name"]
        control = CONTROLS[name]
        body = read_model(row)
        changed = sorted(binding.name for binding in bindings()
                         if any(applies(binding, control.parent, row["goals"], epoch) for epoch in binding.epochs)
                         and not matches_once(body, binding.term))
        if changed != sorted(control.changed_terms):
            raise ValueError(f"Unexpected term changes for {name} in {control.parent}, found {changed}")
        mismatches[name] = changed
    return mismatches


def verify_bindings(cases, evidence):
    # Historical examples establish reproducibility only. They are not Kotlin profiles.
    project = {row["name"]: row for row in cases if not row["name"].startswith("upstream-")}
    bodies = {name: read_model(row) for name, row in project.items()}
    covered = set()
    result = []
    suites = profiles()
    for binding in bindings():
        for epoch in binding.epochs:
            matching = [name for name, row in project.items() if applies(binding, name, row["goals"], epoch)]
            if not matching:
                raise ValueError(f"No proof for {binding.name} at {epoch}")
            for name in matching:
                if not matches_once(bodies[name], binding.term):
                    raise ValueError(f"Expected one occurrence of {binding.name} in {name}")
                covered.add(name)
            checks = []
            for check in binding.observations:
                key = f"{epoch}.{check}"
                for suite in suites:
                    for scenario in FLOWS:
                        trial = f"{suite}/{scenario}"
                        group = "captures" if check in BYTE_CHECKS.split() else "trials"
                        if evidence[group][trial].count(key) != 1:
                            raise ValueError(f"Missing or duplicate {key} for {trial} at {binding.name}")
                checks.append(key)
            result.append({"binding": binding.name, "models": matching, "observations": checks})
    if not suites or not result or covered != project.keys():
        raise ValueError(f"Missing proof correspondence {project.keys() - covered}")
    return result
