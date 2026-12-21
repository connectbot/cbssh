"""Run isolated TLC profiles and check the actual reason for every negative result."""
import re
import shutil
import subprocess
import sys
from pathlib import Path

SOURCE = Path("src/test/resources/tla")
ROOT = Path("build/tla")
CLIENT = "SshClientStateMachine"
BASE = (SOURCE / (CLIENT + ".cfg")).read_text()
profile, java, jar = sys.argv[1:]
if profile not in {"Reference", "Extended", "Progress", "Mutations", "Traces"}:
    raise ValueError(f"Unknown profile {profile}")


def check(name, module, config, *, expected=None, files=None):
    work = ROOT / profile / name
    work.mkdir(parents=True, exist_ok=True)
    for source in SOURCE.glob("Ssh*.tla"):
        shutil.copyfile(source, work / source.name)
    for filename, body in (files or {}).items():
        (work / filename).write_text(body)
    (work / "check.cfg").write_text(config)
    command = [java, "-Xmx2g", "-XX:+UseParallelGC", "-cp", str(Path(jar).resolve()),
               "tlc2.TLC", "-workers", "1", "-config", "check.cfg", module]
    print("Checking", name, flush=True)
    run = subprocess.run(command, cwd=work, stdout=subprocess.PIPE,
                         stderr=subprocess.STDOUT, text=True, timeout=1500)
    out = run.stdout
    (work / "result.log").write_text(out)
    if expected == "Progress":
        # TLC 1.8 names the failed property. These profiles declare only Progress.
        messages = {
            "Error: Temporal properties were violated.",
            "Error: Temporal property Progress was violated.",
        }
        ok = run.returncode == 13 and "State 1:" in out and not messages.isdisjoint(out.splitlines())
    elif expected:
        ok = run.returncode == 12 and f"Invariant {expected} is violated" in out and "State 1:" in out
    else:
        ok = run.returncode == 0 and "No error has been found" in out
    if not ok:
        if module == "Recording":
            indices = re.findall(r"index = (\d+)", out)
            if indices:
                line = int(indices[-1])
                event = files["Recording.tla"].splitlines()[line + 2]
                print(f"{name}: event {line} {event}", flush=True)
        raise SystemExit(f"{name} expected {expected or 'success'}, exit {run.returncode}\n{out[-6000:]}")
    print(*re.findall(r"^(?:\d+ states generated|Finished in|Error:).*", out, re.M), sep="\n")


def reference(size):
    check(f"reference-{size}", CLIENT, BASE.replace("VIEW ModelView", "")
          .replace("MaxChannels = 2", f"MaxChannels = {size}"))


def progress(size):
    for model, stall in [("SshWriter", "StallWriter"), ("SshRequests", "StallReply")]:
        config = f"""SPECIFICATION Spec
CONSTANT Capacity = {size}
CONSTANT {stall} = FALSE
CONSTANT AllowFailure = TRUE
INVARIANT Safety
PROPERTY Progress
CHECK_DEADLOCK FALSE
"""
        check(model, model, config)
        success = config.replace("AllowFailure = TRUE", "AllowFailure = FALSE")
        check(model + "-success", model, success)
        check(model + "-stall", model, success.replace("= FALSE", "= TRUE", 1), expected="Progress")
        check(model + "-witness", model, success + "INVARIANT NoDrain\n", expected="NoDrain")


def mutations():
    filename = CLIENT + "Generated.tla"
    original = (SOURCE / filename).read_text()
    changes = [
        ("early-close", '{"SEND_DATA"}', '{"SEND_DATA", "CLOSE_INBOUND_STREAMS"}',
         "InboundStreamsCloseOnlyOnTermination"),
        ("missed-close", '{"CLOSE_INBOUND_STREAMS"}', '{}', "InboundTerminationClosesStreams"),
        ("sibling", "![activeChannel'] = ChannelTransitionTarget(channels[activeChannel'], channelEvent')",
         "![3 - activeChannel'] = ChannelTransitionTarget(channels[activeChannel'], channelEvent')",
         "ChannelIsolation"),
        ("authentication", "authenticationEstablished' = authenticationEstablished\n", "authenticationEstablished' = TRUE\n",
         "AuthenticationStateIsMonotonic"),
    ]
    for name, before, after, invariant in changes:
        if before not in original:
            raise ValueError(f"Stale mutation {name}")
        for mode in ("projected", "full"):
            config = BASE.split("INVARIANT")[0] + f"INVARIANT {invariant}\nCHECK_DEADLOCK FALSE\n"
            if mode == "full":
                config = config.replace("VIEW ModelView", "")
            check(name + "-" + mode, CLIENT, config, expected=invariant,
                  files={filename: original.replace(before, after)})


def replay(scenario, events, suffix="", expected=None):
    rows = []
    for line in events:
        if not re.fullmatch(r"[A-Za-z]+ \d+ \d+", line):
            raise ValueError(f"Invalid event in {scenario}: {line}")
        kind, token, number = line.split()
        rows.append(f'<<"{kind}",{token},{number}>>')
    fixture = "---- MODULE Recording ----\nEXTENDS SshTraceReplay\nRecorded == <<\n"
    fixture += ",\n".join(rows) + "\n>>\n====\n"
    config = f"""SPECIFICATION Spec
CONSTANT Events <- Recorded
CONSTANT Scenario = "{scenario}"
INVARIANT ValidEvent
INVARIANT Complete
CHECK_DEADLOCK FALSE
"""
    check(scenario + suffix, "Recording", config, expected=expected,
          files={"Recording.tla": fixture})


if profile == "Reference":
    reference(1)
elif profile == "Extended":
    progress(3)
    reference(2)
elif profile == "Mutations":
    mutations()
elif profile == "Progress":
    progress(2)

if profile in ("Traces", "Extended"):
    scenarios = ("batch", "lifecycle", "cancel", "buffered", "shutdown", "exhausted")
    if profile == "Extended":
        scenarios += ("overlap",)
    for scenario in scenarios:
        events = (ROOT / "recordings" / (scenario + ".trace")).read_text().splitlines()
        replay(scenario, events)
        if scenario == "lifecycle":
            altered = events.copy()
            i = next(i for i, row in enumerate(events) if row.startswith("Data "))
            altered[i] = "Data 0 0"
            replay(scenario, altered, "-wrong-channel", "ValidEvent")
        if scenario == "batch":
            replay(scenario, events[:-1], "-truncated", "Complete")
            replay(scenario, events[1:], "-missing", "ValidEvent")
            replay(scenario, events[:1] + ["Unknown 0 0"] + events[1:], "-unknown", "ValidEvent")
            altered = events.copy()
            i = next(i for i, line in enumerate(events) if line.startswith("Written "))
            j = next(i for i, line in enumerate(events) if line.startswith("Receipt "))
            altered[i], altered[j] = altered[j], altered[i]
            replay(scenario, altered, "-reordered", "ValidEvent")
