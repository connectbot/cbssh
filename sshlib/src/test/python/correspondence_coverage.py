"""Join measured JVM correspondence evidence to the reviewed L4 requirements."""
import hashlib
import re
from collections import Counter

PREFIX = "Correspondence/"
COUNTS = ("paths", "transitions", "accepted", "rejected", "effects", "silent", "choices")
INVENTORY_WIDTH = len(COUNTS) + 3  # family, mode and digest


def observation_key(value):
    if len(value) > 180:
        return "sha256:" + hashlib.sha256(value.encode()).hexdigest()
    return value or "-"


def declaration(row):
    mode, *counts, digest = row
    result = dict(mode=mode, digest=digest, **dict(zip(COUNTS, map(int, counts), strict=True)))
    transitions = result["transitions"]
    if (mode not in ("menu", "schedule") or not re.fullmatch("[0-9a-f]{64}", digest)
            or any(result[key] < 0 for key in COUNTS) or not 0 < result["paths"] <= transitions
            or (mode == "menu" and (transitions != result["paths"] or result["choices"]))
            or result["choices"] >= transitions
            or result["accepted"] + result["rejected"] != transitions
            or result["silent"] > transitions or result["silent"] + result["effects"] < transitions):
        raise ValueError(f"Invalid correspondence inventory {row}")
    return result


def detected(row, case):
    path, position, field, value = row
    family, commands = path.split("/")
    ops, index = commands.split(","), int(position)
    if not 1 <= index <= len(ops) or field not in ("acceptance", "state", "effects"):
        raise ValueError(f"Invalid mutation location {row}")
    op = ops[index - 1]
    return (case.get("kind") == "control" and case.get("module") == "KotlinReplay"
            and case.get("expected") == f"{family}.{index}.{op}.{field}"
            and case.get("clean") is True and case.get("path") == path and case.get("op") == op
            and case.get("step") == index and case.get("field") == field
            and isinstance(case.get("correct"), str) and isinstance(case.get("actual"), str)
            and case["correct"] != case["actual"] and observation_key(case["actual"]) == value)


def total(target, name, family):
    target.update({k: family[k] for k in COUNTS})
    target["schedules" if family["mode"] == "schedule" else "menu_edges"] += family["paths"]
    if name.endswith("Tasks") != bool(family["choices"]):
        raise ValueError(f"Expected runnable choices only in continuation fixtures: {name}")
    if family["choices"]:
        target["continuation_schedules"] += family["paths"]


def evaluate_plus(rows, cases, inventory, links, mutations, controls, transitions):
    """Require a complete, exact run from the same build before awarding L4+."""
    errors, passed, killed, linked, exercised = [], set(), set(), set(), set()
    declared, covered = Counter(), Counter()
    details = {}
    for name, module in (("machines", "CorrespondenceMenus"), ("schedules", "ReplayPrograms")):
        case = cases.get(PREFIX + name, {})
        if case.get("kind") != "model" or case.get("module") != module or "Export" not in case.get("properties", []):
            errors.append(f"Missing TLC export {module}")

    runtime = cases.get(PREFIX + "transitions", {})
    observed = runtime.get("observed", {})
    if runtime.get("kind") != "transitions" or runtime.get("module") != "KotlinReplay" or observed != transitions:
        errors.append("Missing or changed Kotlin transitions")
    for name in transitions:
        if inventory.get(name.partition("/")[0], [""])[0] != "menu":
            errors.append(f"No model menu for Kotlin transition {name}")
    exports_ok = not errors
    for family, row in inventory.items():
        expected = declaration(row)
        case = cases.get(PREFIX + "coverage-" + family, {})
        measured = case.get("measured")
        total(declared, family, expected)
        details[family] = dict(declared=expected, measured=measured, divergences=case.get("divergences"))
        if expected["mode"] == "menu":
            names = {n for n in transitions if n.startswith(family + "/")}
            if not any("/@" in n for n in names) or not any("/@" not in n for n in names):
                errors.append(f"Missing initial state or transitions for {family}")
                continue
        if (exports_ok and case.get("kind") == "correspondence" and case.get("module") == "KotlinReplay"
                and type(case.get("divergences")) is int and case["divergences"] == 0 and measured == expected):
            total(covered, family, measured)
            passed.add(family)
        else:
            errors.append(f"Incomplete or divergent Kotlin replay for {family}")

    for name, row in mutations.items():
        case = cases.get(PREFIX + name, {})
        if (detected(row, case) and controls.get(PREFIX + name) == [case["module"], case["expected"]]):
            killed.add(name)
        else:
            errors.append(f"Missing clean replay or wrong divergence for Kotlin mutation {name}")

    expected_cases = {"machines", "schedules", "transitions", *mutations, *("coverage-" + name for name in inventory)}
    extra = {key.removeprefix(PREFIX) for key in cases if key.startswith(PREFIX)} - expected_cases
    if extra:
        errors.append(f"Unregistered correspondence evidence {sorted(extra)}")
    if rows.keys() != links.keys():
        errors.append(f"Unexpected or missing L4+ mappings {sorted(rows.keys() ^ links.keys())}")

    for key, row in rows.items():
        families, seeds = (part.split(";") for part in links.get(key, ["", ""]))
        checks, faults = set(families), set(seeds)
        linked.update(checks)
        exercised.update(faults)
        missing = checks - passed
        missing.update(faults - killed)
        if len(families) != len(checks) or len(seeds) != len(faults):
            missing.add("duplicate mapping")
        if not any(inventory.get(f, [""])[0] == "schedule" for f in checks):
            missing.add("bounded schedule")
        for name in faults & mutations.keys():
            if mutations[name][0].partition("/")[0] not in checks:
                missing.add(f"replay family for {name}")
        if missing:
            errors.append(f"{key} incomplete L4+ evidence {sorted(missing)}")
        row.update(families=families, mutations=seeds, l4plus=row["level"] == 4 and not missing)
    if inventory.keys() - linked:
        errors.append(f"Unmapped correspondence families {sorted(inventory.keys() - linked)}")
    if mutations.keys() - exercised:
        errors.append(f"Unmapped Kotlin mutations {sorted(mutations.keys() - exercised)}")

    for name, command in transitions.items():
        key = "starts" if "/@" in name else "kotlin_transitions"
        declared[key] += 1
        if observed.get(name) == command:
            covered[key] += 1
    counts = [data["divergences"] for data in details.values()]
    divergences = sum(counts) if counts and all(type(n) is int and n >= 0 for n in counts) else None
    return dict(declared=dict(declared), covered=dict(covered), families=details,
                mutations=len(mutations), detected=len(killed), divergences=divergences,
                l4plus=sum(row["l4plus"] for row in rows.values())), errors


def coverage_lines(result):
    lines = ["### Kotlin and TLA+ correspondence", "",
             "Coverage counts each command prefix once per family. Every replay checks every step, including silence.",
             "", "| Family | Mode | Paths | Transitions | Accepted | Rejected | Effects | Silent | Ready choices |",
             "|---|---|---:|---:|---:|---:|---:|---:|---:|"]
    for family, data in result["families"].items():
        want = data["declared"]
        got = data["measured"] or {}
        values = " | ".join(f"{got.get(k, '–')}/{want[k]}" if want[k] or got.get(k) else "–" for k in COUNTS)
        lines.append(f"| {family} | {want['mode']} | {values} |")
    return lines
