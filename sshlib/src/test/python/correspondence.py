"""Replay independent TLC command graphs and bounded schedules against a Kotlin JVM.

Expectations stay in Python. Each replay starts from fresh objects and emits one
record per operation. No subsequence matching, ignored suffix or inferred result.
"""
from itertools import permutations, product
import hashlib
import json
import subprocess
from collections import defaultdict, deque
from dataclasses import dataclass
from pathlib import Path
from typing import NamedTuple

from correspondence_coverage import INVENTORY_WIDTH, observation_key
from formal_coverage import read_rows
from kotlin_refinement import compile_sources

SOURCE = Path("src/test/resources/tla")

MAIN = "org.connectbot.sshlib.client.verification.Correspondence"
CONFIG = "INIT Init\nNEXT Next\nCHECK_DEADLOCK FALSE\nINVARIANT Export\n"


def canonical(item):
    return json.dumps(item, sort_keys=True, separators=(",", ":"))


def records(output):
    # PrintT quotes strings, including the JSON string emitted by the Json module.
    for line in output.splitlines():
        if line.startswith('"['):
            yield json.loads(json.loads(line))


def fields(values):
    return ",".join(str(v).lower() if isinstance(v, bool) else str(v) for v in values)


@dataclass(frozen=True)
class Step:
    op: str
    accepted: bool
    state: str
    effects: tuple

    @property
    def observation(self):
        return str(self.accepted).lower(), self.state, fields(self.effects)


def step(op, ok, state, effects):
    if not (isinstance(op, str) and op and isinstance(ok, bool)
            and isinstance(state, list) and isinstance(effects, list)):
        raise ValueError(f"Invalid step {op, ok, state, effects}")
    for value in [op, *state, *effects]:
        if type(value) not in (str, int, bool) or any(c in str(value) for c in ",\n\r\t") or value == "":
            raise ValueError(f"Invalid observation field {value!r}")
    return Step(op, ok, fields(state), tuple(effects))


@dataclass(frozen=True)
class Trial:
    family: str
    steps: tuple
    schedule: bool = False

    @property
    def commands(self):
        return fields(s.op for s in self.steps)

    def __str__(self):
        return f"{self.family}/{self.commands}"


def menus(output):
    """One shortest reaching prefix per node, followed by every input including refusals."""
    roots, graphs = {}, defaultdict(dict)
    for tag, family, initial, node, arcs in records(output):
        state = canonical(node)
        if tag != "Menu" or not arcs or state in graphs[family]:
            raise ValueError(f"Bad or duplicate menu {family} {node}")
        if initial:
            if family in roots:
                raise ValueError(f"Ambiguous initial state for {family}")
            roots[family] = state
        menu = graphs[family][state] = {}
        for op, after, ok, projection, effects in arcs:
            if op in menu:
                raise ValueError(f"Nondeterministic menu {family} {node} {op}")
            if family == "Channel" and ok and node != "Unallocated":
                # ChannelAcceptedTransition has one set-valued callback, even for {}.
                effects = ["callback", *sorted(effects)]
            menu[op] = canonical(after), step(op, ok, projection, effects)

    for family, graph in graphs.items():
        queue = deque([(roots[family], ())])
        seen = set()
        while queue:
            state, prefix = queue.popleft()
            if state in seen:
                continue
            seen.add(state)
            for _, (after, event) in sorted(graph[state].items()):
                trace = (*prefix, event)
                yield Trial(family, trace)
                if after not in seen:
                    queue.append((after, trace))
        if seen != graph.keys():
            raise ValueError(f"Unreachable {family} states")


def schedules(output):
    for tag, family, trace in records(output):
        if tag != "Schedule" or not trace:
            raise ValueError(f"Invalid schedule {family} {trace}")
        yield Trial(family, tuple(step(*event) for event in trace), schedule=True)


def read_observations(path, trials):
    """A crash, wrong case or missing observation must never count as killing a mutant."""
    with path.open() as stream:
        for i, trial in enumerate(trials):
            for j, expected in enumerate(trial.steps):
                parts = stream.readline().removesuffix("\n").split("\t")
                if (len(parts) != 6 or parts[:3] != [str(i), str(j), expected.op]
                        or parts[3] not in ("true", "false")):
                    raise ValueError(f"Malformed observation for {trial} step {j+1}: {parts}")
                if not parts[4] or any(not v for v in parts[4].split(",")) or (
                        parts[5] and any(not v for v in parts[5].split(","))):
                    raise ValueError(f"Empty observation field for {trial} step {j+1}")
                yield i, j, expected, tuple(parts[3:])
        if stream.read():
            raise ValueError("Kotlin emitted extra observations")


class Difference(NamedTuple):
    index: int
    path: str
    step: int
    op: str
    field: str
    expected: str
    observed: str


def compare(path, trials):
    differences = []
    for i, index, expected, actual in read_observations(path, trials):
        for label, want, got in zip(("acceptance", "state", "effects"), expected.observation, actual):
            if want != got:
                differences.append(Difference(i, str(trials[i]), index + 1, expected.op, label, want, got))
    return differences


def replay(work, java, runtime, trials, name="baseline", mutations=None):
    inputs, results = work / (name + ".inputs"), work / (name + ".observations")
    if mutations is not None and len(mutations) != len(trials):
        raise ValueError("Missing mutation selectors")
    with inputs.open("w") as stream:
        for i, t in enumerate(trials):
            selector = "" if mutations is None else "\t" + mutations[i]
            stream.write(f"{i}\t{t.family}\t{t.commands}{selector}\n")
    results.unlink(missing_ok=True)
    results.with_suffix(".observations.transitions").unlink(missing_ok=True)
    (work / (name + ".differences")).unlink(missing_ok=True)
    log = work / (name + ".log")
    with log.open("w") as stream:
        command = [java, "-Xmx1g", "-cp", runtime, MAIN, inputs, results]
        if mutations is not None:
            command.append("controls")
        result = subprocess.run(command, stdout=stream, stderr=subprocess.STDOUT, timeout=300)
    if result.returncode:
        print(log.read_text()[-5000:])
        result.check_returncode()
    differences = compare(results, trials)
    if differences:
        (work / (name + ".differences")).write_text("\n".join(map(canonical, differences)) + "\n")
    if name != "mutants" and differences:
        raise ValueError(f"{len(differences)} Kotlin/TLA+ divergences. First: {differences[0]}")
    return differences


def plans(text):
    """Validate the independent schedule denominator; TLC chooses the next enabled action."""
    declared = []
    expected = set()
    for row in text.splitlines():
        if not row or row.startswith("#"):
            continue
        family, before, race, precedence, after = row.split("\t")

        def split(value):
            return [] if value == "-" else value.split(",")

        competing = split(race)
        # Alternatives in the fixed prefix/suffix are explicit input partitions.
        variants = [word.split("|") for word in split(before) + split(after)]
        for fixed in product(*variants):
            n = len(split(before))
            prefix, suffix = list(fixed[:n]), list(fixed[n:])
            edges = [pair.split("<") for pair in split(precedence)]
            operations = [family, *prefix, *competing, *suffix]
            if (not all(word.isascii() and word.isalnum() for word in operations)
                    or len(set(competing)) != len(competing) or len(competing) > 7
                    or not all(len(pair) == 2 and set(pair) <= set(competing) for pair in edges)):
                raise ValueError(f"Invalid bounded program {row}")
            # Enumerate independently of TLC. In particular, a deadlocked or
            # accidentally over-constrained model cannot silently drop an ordering.
            count = 0
            for order in permutations(competing):
                if all(order.index(a) < order.index(b) for a, b in edges):
                    key = family, tuple([*prefix, *order, *suffix])
                    if not key[1] or key in expected:
                        raise ValueError(f"Empty or duplicate program {row}")
                    expected.add(key)
                    count += 1
            if not count:
                raise ValueError(f"No legal order {row}")
            declared.append([family, prefix, competing, edges, suffix])
    if not declared:
        raise ValueError("No schedules declared")
    return declared, expected


def tla_value(value):
    if isinstance(value, list):
        return "<<" + ",".join(map(tla_value, value)) + ">>"
    return json.dumps(value)


def programs(check, text):
    declared, expected = plans(text)
    spec = ("---- MODULE ReplayPrograms ----\nEXTENDS CorrespondenceSchedules\n"
            "Inputs == {\n" + ",\n".join(map(tla_value, declared)) + "}\n"
            "Start == plan \\in Inputs /\\ Init\n====\n")
    output = check("schedules", "ReplayPrograms", CONFIG.replace("INIT Init", "INIT Start"),
                   files={"ReplayPrograms.tla": spec})
    for trial in schedules(output):
        key = trial.family, tuple(s.op for s in trial.steps)
        if key not in expected:
            raise ValueError(f"Unknown or duplicate TLC schedule {trial}")
        expected.remove(key)
        yield trial
    if expected:
        raise ValueError(f"Missing {len(expected)} TLC schedules including {min(expected)}")


def check_runnable_choices(trials):
    """For manual dispatchers explore every runnable next coroutine.

    This cross-check is separate from checking the input permutations. Even if
    a whole valid scheduling branch is omitted from the table, a runnable
    continuation at its parent must still have a child path.
    """
    ready, explored = {}, defaultdict(set)
    for trial in trials:
        if not trial.family.endswith("Tasks"):
            continue
        prefix = (trial.family,)
        for index, event in enumerate(trial.steps):
            prefix += (event.op,)
            names = event.state.split(",", 1)[0]
            ready[prefix] = set() if names == "-" else set(names.split("+"))
            if index + 1 < len(trial.steps):
                choice = trial.steps[index + 1].op
                if choice != "Stop":
                    explored[prefix].add(choice.removeprefix("Resume"))
    totals = defaultdict(int)
    for prefix, names in ready.items():
        if names != explored[prefix]:
            raise ValueError(f"Runnable choices at {prefix}: {names}, explored {explored[prefix]}")
        totals[prefix[0]] += len(names)
    return totals


def check_transitions(output, actual, reviewed):
    """Independently compare the constructor leaves to the initial TLA+ nodes."""
    initial = {}
    for _, family, start, node, arcs in records(output):
        if not start:
            continue
        if family == "Channel":
            for event, _, _, state, _ in arcs:
                initial[f"{family}/@{event}"] = [fields(state)]
        else:
            if family == "Global":
                phase = "Closed" if node["closed"] else "Active"
            else:
                phase = node["phase"] if isinstance(node, dict) else node
            initial[f"{family}/@Init"] = [phase]
    if not initial or initial != {key: row for key, row in actual.items() if "/@" in key}:
        raise ValueError(f"Kotlin startup differs from model {initial}")
    for name in sorted(actual.keys() | reviewed.keys()):
        if actual.get(name) != reviewed.get(name):
            raise ValueError(f"Review Kotlin transition {name}: {reviewed.get(name)} -> {actual.get(name)}")


def inventory(trials):
    """One transition per unique command prefix, one slot per ordered observable effect.

    Replayed common prefixes count once, including when multiple terminal paths
    share them. A menu supplies a separate trace ending on each outgoing arc.
    """
    families = defaultdict(list)
    for trial in trials:
        families[trial.family].append(trial)
    summary = {}
    for family, paths in sorted(families.items()):
        choices = check_runnable_choices(paths)[family]
        prefixes, commands, digest = {}, set(), hashlib.sha256()
        schedule = paths[0].schedule
        for trial in sorted(paths, key=str):
            if trial.schedule != schedule or not trial.steps or trial.commands in commands:
                raise ValueError(f"Duplicate, empty or inconsistent path {trial}")
            commands.add(trial.commands)
            prefix = ()
            trace = []
            for event in trial.steps:
                prefix += (event.op,)
                if prefixes.setdefault(prefix, event) != event:
                    raise ValueError(f"Future input changed the observation at {family}/{prefix}")
                trace.append((event.op, *event.observation))
            digest.update((canonical(trace) + "\n").encode())
        if not schedule and len(prefixes) != len(paths):
            raise ValueError(f"Incomplete command menu for {family}")
        events = list(prefixes.values())
        summary[family] = dict(mode="schedule" if schedule else "menu", paths=len(paths),
                               transitions=len(events), accepted=sum(e.accepted for e in events),
                               rejected=sum(not e.accepted for e in events),
                               effects=sum(len(e.effects) for e in events),
                               silent=sum(not e.effects for e in events), choices=choices, digest=digest.hexdigest())
    if not summary:
        raise ValueError("Empty correspondence inventory")
    return summary


def checked_inventory(trials, reviewed, proposal=None):
    result = inventory(trials)
    if proposal is not None:
        # A reviewer can diff changes to all families, even when the run
        # fails on the first changed row. Never update the source register.
        proposal.write_text("# Family\tMode\tPaths\tTransitions\tAccepted\tRejected\tEffect slots\tSilent\tReady choices\tSHA-256\n"
                            + "".join("\t".join([family, *map(str, values.values())]) + "\n"
                                      for family, values in result.items()))
    for family in sorted(reviewed.keys() | result.keys()):
        actual = list(map(str, result[family].values())) if family in result else None
        if actual != reviewed.get(family):
            raise ValueError(f"Review correspondence inventory for {family}: {reviewed.get(family)} -> {actual}")
    return result


def observed_inventory(path, trials):
    # Derive measured counts and trace digests from the JVM output. Only the
    # commands, family and schedule/menu distinction come from the input list.
    observed, events = [], []
    for i, index, _, (accepted, state, effects) in read_observations(path, trials):
        trial = trials[i]
        events.append(Step(trial.steps[index].op, accepted == "true", state,
                           tuple(effects.split(",")) if effects else ()))
        if len(events) == len(trial.steps):
            observed.append(Trial(trial.family, tuple(events), trial.schedule))
            events = []
    return inventory(observed)


def require_detection(controls, targets, differences):
    """Pin the first divergence, including the precise wrong value. No generic failure kills."""
    first = {}
    for diff in differences:
        first.setdefault(diff.index, diff)
    results = {}
    errors = []
    for i, (name, (path, position, field, actual)) in enumerate(controls.items()):
        trial = targets[i]
        diff = first.get(i)
        if not diff:
            errors.append(f"Undetected Kotlin mutation {name} on {path}")
            continue
        if (diff.path, str(diff.step), diff.field, observation_key(diff.observed)) != (path, position, field, actual):
            errors.append(f"Wrong first divergence for {name}, expected {controls[name]}, observed {diff}")
            continue
        results[name] = dict(kind="control", module="KotlinReplay",
                             expected=f"{trial.family}.{position}.{diff.op}.{field}",
                             path=path, step=diff.step, op=diff.op, field=field,
                             correct=diff.expected, actual=diff.observed, clean=True)
    if errors:
        raise ValueError("\n".join(errors))
    return results


def check_mutations(work, java, compiler, runtime, main_classes, trials):
    from correspondence_mutations import mutants
    controls = read_rows((SOURCE / "correspondence-mutations.tsv").read_text(), 5)
    contents = mutants(set(controls))
    indexed = {str(t): t for t in trials}
    targets = [indexed[path] for path, *_ in controls.values()]
    print(f"Checking {len(targets)} Kotlin mutations and clean replays", flush=True)
    private = compile_sources(work / "private", java, compiler, runtime, main_classes, contents)
    replay(work, java, private, targets, "clean", ["-"] * len(targets))
    differences = replay(work, java, private, targets, "mutants", list(controls))
    return require_detection(controls, targets, differences)


def check_isolation(main_classes):
    """Keep replay classes and private mutation switches off the production path."""
    classes = list(Path(main_classes).rglob("*.class"))
    if not classes:
        raise ValueError("Missing production classes")
    for file in classes:
        encoded = file.read_bytes()
        if any(marker in encoded for marker in (b"cbssh.mutation", b"ssh.fault", b"sshlib/client/verification/")):
            raise ValueError(f"Verification code in production classes: {file}")


def run(check, work, java, compiler, runtime, main_classes):
    check_isolation(main_classes)
    machines = check("machines", "CorrespondenceMenus", CONFIG)
    trials = list(menus(machines))
    trials.extend(programs(check, (SOURCE / "schedules.tsv").read_text()))
    trials.sort(key=str)
    reviewed = read_rows((SOURCE / "correspondence.tsv").read_text(), INVENTORY_WIDTH)
    summary = checked_inventory(trials, reviewed, work / "proposed-inventory.tsv")
    print(f"Checking {len(trials)} correspondence paths", flush=True)
    replay(work, java, runtime, trials)
    measured = observed_inventory(work / "baseline.observations", trials)
    if measured != summary:
        raise ValueError("Measured replay inventory differs from the declared obligations")
    results = {"coverage-" + family: dict(kind="correspondence", module="KotlinReplay",
                                         measured=measured[family], divergences=0)
               for family in summary}
    actual = read_rows((work / "baseline.observations.transitions").read_text(), 2)
    transitions = read_rows((SOURCE / "kotlin-transitions.tsv").read_text(), 2)
    check_transitions(machines, actual, transitions)
    results["transitions"] = dict(kind="transitions", module="KotlinReplay", observed=actual)
    results.update(check_mutations(work, java, compiler, runtime, main_classes, trials))
    return results
