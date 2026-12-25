"""Link reviewed process fragments to profile observations. This is a syntactic drift check."""
from dataclasses import dataclass
import hashlib
import re

from proofs import BUILD, CONTROLS, SOURCE
from review import uncomment
from replay import EPOCHS, FLOWS
from witnesses import BYTE_CHECKS, profiles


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
                or stage not in ("initial", "rekey", "both") or not checks.split() or not term.strip()):
            raise ValueError(f"Invalid or duplicate process binding {name}")
        names.add(name)
        # The cutover model fixes its old epoch to the initial exchange.
        applicable = EPOCHS[:2] if group == "cutover" else EPOCHS
        epochs = tuple(e for e in applicable if stage == "both" or stage == ("initial" if e == "initial" else "rekey"))
        yield Binding(name, group, epochs, tuple(checks.split()), term)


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
    stage = "initial" if epoch == "initial" else "rekey"
    if group == "traffic":
        # The live games must retain every reviewed handshake fragment.
        return binding.group in {"hybrid", "traffic"} and name.startswith("traffic-" + stage + "-")
    return group == binding.group and (group != "hybrid" or name.startswith(stage + "-"))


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


def required_links(cases):
    """Derive all required links without trusting a shard's coverage counts."""
    project = {row["name"]: row for row in cases if not row["name"].startswith("upstream-")}
    covered = set()
    result = []
    for binding in bindings():
        for epoch in binding.epochs:
            matching = [name for name, row in project.items() if applies(binding, name, row["goals"], epoch)]
            if not matching:
                raise ValueError(f"No proof for {binding.name} at {epoch}")
            covered.update(matching)
            checks = [f"{epoch}.{key}" for key in binding.observations]
            result.append({"binding": binding.name, "models": matching, "observations": checks})
    if not result or covered != project.keys():
        raise ValueError(f"Missing proof correspondence {project.keys() - covered}")
    return result


def checked_links(cases):
    """The proof producer checks each link against the actual expanded process."""
    bodies = {row["name"]: read_model(row) for row in cases if not row["name"].startswith("upstream-")}
    terms = {binding.name: binding.term for binding in bindings()}
    links = required_links(cases)
    for link in links:
        binding = link["binding"]
        for name in link["models"]:
            if not matches_once(bodies[name], terms[binding]):
                raise ValueError(f"Expected one occurrence of {binding} in {name}")
    return links


def verify_observations(links, evidence):
    suites = profiles()
    if not suites or not links:
        raise ValueError("Missing Kotlin profile or proof links")
    for link in links:
        for key in link["observations"]:
            check = key.split(".", 1)[1]
            group = "captures" if check in BYTE_CHECKS.split() else "trials"
            for suite in suites:
                for scenario in FLOWS:
                    trial = f"{suite}/{scenario}"
                    if evidence[group][trial].count(key) != 1:
                        raise ValueError(f"Missing or duplicate {key} for {trial} at {link['binding']}")
