"""Regression checks for the Kotlin adapters outside the extracted JVM methods."""

from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
import difflib
from itertools import groupby, permutations, product
import os
from pathlib import Path
import subprocess
import sys

# Use exactly the same isolated Kotlin compiler as the TLA+ correspondence checks.
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "python"))
from kotlin_refinement import CLIENT, compile_sources, replace

MAIN = "org.connectbot.sshlib.client.verification.ChannelRequestReplay"
PROGRAMS = ("exec", "shell", "subsystem")
# Review operations and arguments separately from the oracle's predictions.
# An omitted argument means zero. Keep unambiguous wire and caller numbers.
HISTORIES = {
    "ordinary": "open@87 exec success",
    "wrongLocal": "open@44 exec success@44",
    "unknownChannel": "open@19 unknown@19",
    "duplicate": "open@53 shell success failure",
    "unsigned": "open@4294967295 exec status failure unknown remote",
    "cancelStop": "open@67 pty cancel stop",
    "cancelClose": "open@75 exec cancel remote",
    "siblingClose": "open@1 open exec shell@1 remote success@1 stop",
    "retryBeforeReceipt": "open@12 pause shell failure subsystem release success",
    "crossed": "open@1 open pause exec@1 pty success@1 unknown status@1 release failure remote signal@1 stop",
    "cancelSuccess": "open@80 exec cancel success shell subsystem exec resize",
    "cancelFailure": "open@71 shell cancel exec silent failure subsystem success shell",
    "independent": "open@61 open@23 exec exec@1 success@1 status@1 failure shell unknown success remote@1 stop",
    "silent": "open@71 agent silent env quiet failure pty success shell success signal status",
    "earlyCancel": "open@48 before exec success",
    "submittedCancel": "open@23 submitted exec success",
    "lateReceipt": "open@90 pause exec success subsystem release remote",
    "queued": "open@70 pause resize pty shell cancel@1 release success shell success",
    "closeQueued": "open@73 pause resize exec remote release",
    "halfClose": "open@7 exec local status resize success remote stop shell",
    "localInput": "open@72 invalid exec cancelExit status failure stop invalid shell",
    "replace": "open@66 env remote open@66 shell@1 success@1 exec signal@1",
    "directReuse": "open@27 remote open@27 stale exec@1 success@1",
    "shutdown": "open@69 open@65 shell pty@1 cancel stop",
    "writeLoss": "open@68 pause shell success stop",
    "writeFailure": "open@1 open pause exec@1 pty success@1 writeError",
    "writeCancelled": "open@54 pause shell cancel writeError",
    "unsolicited": "open@55 silent success",
    "earlyReply": "open@64 pause resize exec failure timeout",
}


def required_inputs():
    required = dict(HISTORIES)
    for first, second, reply, cancel in product(PROGRAMS, PROGRAMS, ("success", "failure"), ("true", "false")):
        cancelled = "cancel " if cancel == "true" else ""
        retry = " success" if reply == "failure" else ""
        required[f"{first}-{reply}-{cancel}-{second}"] = f"open@93 {first} {cancelled}{reply} {second}{retry}"
    for reply in ((), ("success",), ("failure",)):
        for order in permutations(("cancel", "resume", "release", "stop") + reply):
            if reply and order.index(reply[0]) > order.index("stop"):
                continue
            required["race-" + "-".join(order)] = "open@51 pause held " + " ".join(order)

    def operation(token):
        op, _, arg = token.partition("@")
        return op, arg or "0"

    return {name: [operation(token) for token in actions.split()] for name, actions in required.items()}


def histories(rows):
    if any(len(row) != 8 for row in rows):
        raise ValueError("Malformed observation in channel request scenarios")
    required = required_inputs()
    groups = {}
    for name, group in groupby(rows, key=lambda row: row[0]):
        steps = list(group)
        if name in groups or [(r[1], r[2]) for r in steps] != required.pop(name, None):
            raise ValueError(f"Unexpected or incomplete history: {name}")
        if "waiting" in steps[-1][4]:
            raise ValueError(f"Unresolved caller in {name}")
        if "waiting" in steps[-1][7]:
            raise ValueError(f"Unresolved reply promise in {name}")
        groups[name] = steps
    if required:
        raise ValueError(f"Missing histories: {sorted(required)}")
    return groups


@dataclass(frozen=True)
class Fault:
    name: str
    source: str
    before: str
    after: str
    history: str
    step: str
    column: int
    observed: str


# The first difference must be at this action and in this column, with this value.
WIRE, RESULTS, SLOTS, ERROR, PROMISES = 3, 4, 5, 6, 7
FAULTS = (
    Fault("stale-entry", "SshConnection", "isCurrentSession(channel, session.channel)",
          "isCurrentSession(if (@fault) session.channel else channel, session.channel)",
          "directReuse", "stale", WIRE, "shell/27/1/-"),
    Fault("lose-accepted-reply", "ProtocolExecutor", "val (value, receipts) = command.result.await()",
          "val (value, receipts) = command.result.await()\n            if (@fault) closed?.let { throw it }",
          "race-success-release-stop-resume-cancel", "resume", RESULTS, "failed-TransportException"),
    Fault("reverse-writes", "PacketWriter",
          "pending.firstOrNull { eligible(keyExchanges, it.type) }",
          "(if (@fault) pending.lastOrNull() else "
          "pending.firstOrNull { eligible(keyExchanges, it.type) })",
          "crossed", "release", WIRE, "reply/0/99,reply/1/100,pty-req/1/1/tty1/80x24/0x0/00"),
    Fault("ignore-cancellation", "ProtocolExecutor", "caller?.ensureActive()",
          "if (!@fault) caller?.ensureActive()",
          "submittedCancel", "submitted", WIRE, "shell/23/1/-"),
    Fault("no-selection", "SshConnection", "beforeWrite = requests::writing",
          "beforeWrite = { if (!@fault) requests.writing() }",
          "ordinary", "exec", SLOTS, "queued-start/idle/waiting"),
    Fault("wrong-peer", "SshConnection",
          "setRecipientChannel(recipientChannel.toLong())\n            setRequestType(createAsciiString(requestType))",
          "setRecipientChannel(if (@fault) 0L else recipientChannel.toLong())\n"
          "            setRequestType(createAsciiString(requestType))",
          "ordinary", "exec", WIRE, "exec/0/1/cmd0"),
    Fault("refuse-success", "SshConnection", "receiveChannelReply(recipientChannel, success = true)",
          "receiveChannelReply(recipientChannel, success = !@fault)",
          "ordinary", "success", RESULTS, "no"),
    Fault("optimistic", "SessionChannel", "return pendingReply?.await() ?: true",
          "return if (@fault) true else pendingReply?.await() ?: true",
          "ordinary", "exec", RESULTS, "yes"),
    Fault("early-receipt", "PacketWriter", "active.forEach { it.before() }",
          "active.forEach { it.before(); if (@fault && it.type == 98) it.completion.complete(Unit) }",
          "lateReceipt", "success", RESULTS, "yes"),
    Fault("answer-silent", "SshConnection", "SshChannelEffect.SEND_REQUEST_REPLY in transition.effects,",
          "@fault || SshChannelEffect.SEND_REQUEST_REPLY in transition.effects,",
          "silent", "quiet", WIRE, "reply/71/100"),
    Fault("skip-disconnect", "SshChannelRegistry",
          "if (entry is Entry.Established.Session) entry.requests.abort(cause)",
          "if (!@fault && entry is Entry.Established.Session) entry.requests.abort(cause)",
          "cancelStop", "stop", SLOTS, "owed/idle/unknown"),
    Fault("skip-peer-close", "SshConnection", "if (entry.requests.hasPending())",
          "if (!@fault && entry.requests.hasPending())",
          "cancelClose", "remote", SLOTS, "owed-start/idle/unknown"),
    Fault("wrong-promise-failure", "SshConnection",
          'entry.requests.abort(TransportException("Channel closed before request reply"))',
          'entry.requests.abort(if (@fault) IllegalStateException() else '
          'TransportException("Channel closed before request reply"))',
          "cancelClose", "remote", PROMISES, "failed-IllegalStateException"),
    Fault("wrong-error", "SshConnection",
          'throw ProtocolViolationException("Channel reply with no issued request for channel $recipientChannel")',
          'throw if (@fault) IllegalStateException() else '
          'ProtocolViolationException("Channel reply with no issued request for channel $recipientChannel")',
          "wrongLocal", "success", ERROR, "IllegalStateException"),
)


def sources():
    copies = {}
    for fault in FAULTS:
        filename = fault.source + ".kt"
        if filename not in copies:
            copies[filename] = (CLIENT / filename).read_text()
        active = f'(System.getProperty("cbssh.channel.fault") == "{fault.name}")'
        copies[filename] = replace(copies[filename], fault.before, fault.after.replace("@fault", active))
    return copies


def execute(work, java, runtime, rows, target, fault=""):
    # No expected answer or snapshot is included in the input to the JVM.
    inputs = work / (target.stem + ".inputs.tsv")
    inputs.write_text("".join("\t".join(row[:3]) + "\n" for row in rows))
    target.unlink(missing_ok=True)
    log = target.with_suffix(".log")
    with log.open("w") as output:
        args = [java, "-cp", runtime]
        if fault:
            args += [f"-Dcbssh.channel.fault={fault}"]
        process = subprocess.run([*args, MAIN, inputs, target], stdout=output,
                                 stderr=subprocess.STDOUT, timeout=120)
    if process.returncode:
        print(log.read_text()[-5000:])
        process.check_returncode()
    actual = [line.split("\t") for line in target.read_text().splitlines()]
    if len(actual) != len(rows) or any(len(a) != 8 or a[:3] != b[:3] for a, b in zip(actual, rows)):
        raise ValueError(f"Missing, extra or reordered observations in {target.name}")
    return actual


def compare(expected, actual):
    if actual != expected:
        diff = difflib.unified_diff(list(map("\t".join, expected)), list(map("\t".join, actual)),
                                    fromfile="Lean", tofile="Kotlin", lineterm="")
        raise ValueError("Channel request replay diverged\n" + "\n".join(diff))


def detect(fault, expected, actual):
    if len(expected) != len(actual) or any(len(a) != 8 or a[:3] != b[:3] for a, b in zip(actual, expected)):
        raise ValueError(f"Missing, extra or reordered steps for {fault.name}")
    for row, result in zip(expected, actual, strict=True):
        if row != result:
            if (row[1] == fault.step and row[fault.column] != result[fault.column]
                    and result[fault.column] == fault.observed):
                return
            raise ValueError(f"Wrong divergence for {fault.name}: {row} vs {result}")
    raise ValueError(f"Undetected channel adapter mutation: {fault.name}")


def packaged_runtime(runtime, main_classes, library):
    entries = runtime.split(os.pathsep)
    if str(main_classes) in entries or not entries[0].endswith(".jar") or entries.count(entries[0]) != 1:
        raise ValueError("Replay requires the packaged library first and no loose main classes")
    if Path(entries[0]).read_bytes() != Path(library).read_bytes():
        raise ValueError("Replay library differs from the archive decoded for Lean")
    return os.pathsep.join([str(library), *entries[1:]])


def compile_adapters(work, java, compiler, runtime, main_classes):
    return compile_sources(work / "adapters", java, compiler, runtime, main_classes, sources())


def check_adapters(work, build, java, private, runtime, main_classes, library, rows):
    groups = histories(rows)
    production = packaged_runtime(runtime, main_classes, library)
    compare(rows, execute(work, java, production, rows, build / "observed.tsv"))
    # Only the intentional private replacements precede the JAR.
    classes, _, rest = private.partition(os.pathsep)
    if not classes or rest != runtime:
        raise ValueError("Unexpected private adapter classpath")
    shadow = classes + os.pathsep + production
    compare(rows, execute(work, java, shadow, rows, build / "clean.tsv"))

    def check_fault(fault):
        expected = groups[fault.history]
        actual = execute(work, java, shadow, expected, work / f"{fault.name}.tsv", fault.name)
        detect(fault, expected, actual)
        print(f"Detected {fault.name} at {fault.history}/{fault.step}", flush=True)
        return [(fault.name, *row) for row in actual]

    # Each control gets fresh, disjoint observations, input files and a JVM.
    with ThreadPoolExecutor(max_workers=2) as pool:
        cases = list(pool.map(check_fault, FAULTS))
    (build / "adapter-controls.tsv").write_text("".join("\t".join(row) + "\n" for case in cases for row in case))
    return len(groups), len(rows)
