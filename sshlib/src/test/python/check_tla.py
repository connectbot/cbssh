"""Run isolated TLC profiles and check the actual reason for every negative result."""
import json
import re
import shutil
import subprocess
import sys
from functools import partial
from threading import Lock
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

SOURCE = Path("src/test/resources/tla")
ROOT = Path("build/tla")
CLIENT = "SshClientStateMachine"
BASE = (SOURCE / (CLIENT + ".cfg")).read_text()
profile, java, jar, *classpath = sys.argv[1:]
if profile not in {"Reference", "Extended", "Progress", "Mutations", "Traces",
                   "Implementation", "Counterexamples", "Comparisons", "ChannelFlow", "System", "Contracts", "Correspondence"}:
    raise ValueError(f"Unknown profile {profile}")


# Publish only after the entire profile passes, including Java replay and
# counterexample location checks. Old TLC directories are diagnostic only.
evidence = ROOT / "evidence" / (profile + ".json")
evidence.parent.mkdir(parents=True, exist_ok=True)
evidence.unlink(missing_ok=True)
results = {}
result_lock = Lock()


def check(name, module, config, *, expected=None, files=None, event_index=None, dump=False):
    work = ROOT / profile / name
    work.mkdir(parents=True, exist_ok=True)
    for source in SOURCE.glob("*.tla"):
        shutil.copyfile(source, work / source.name)
    for filename, body in (files or {}).items():
        (work / filename).write_text(body)
    (work / "check.cfg").write_text(config)
    command = [java, "-Xmx2g", "-XX:+UseParallelGC", "-cp", str(Path(jar).resolve()),
               "tlc2.TLC", "-workers", "1", "-config", "check.cfg", module]
    if profile == "Contracts":
        # These small independent TLC runs finish before the optimizing JIT pays off.
        command.insert(1, "-XX:TieredStopAtLevel=1")
    if dump:
        (work / "trace.json").unlink(missing_ok=True)
        command[-1:-1] = ["-dumpTrace", "json", "trace.json"]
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
    indices = re.findall(r"index = (\d+)", out) if module == "Recording" else []
    if event_index is not None:
        ok = ok and bool(indices) and int(indices[-1]) == event_index
    if not ok:
        if indices:
            line = int(indices[-1])
            event = files["Recording.tla"].splitlines()[line + 2]
            print(f"{name}: event {line} {event}, expected index {event_index}", flush=True)
        raise SystemExit(f"{name} expected {expected or 'success'}, exit {run.returncode}\n{out[-6000:]}")
    print(*re.findall(r"^(?:\d+ states generated|Finished in|Error:).*", out, re.M), sep="\n")

    kind = "model"
    if expected:
        kind = "witness" if dump or expected == "NoDrain" else "control"
    with result_lock:
        if name in results:
            raise ValueError(f"Duplicate TLC case {profile}/{name}")
        results[name] = dict(kind=kind, module=module, expected=expected,
                             properties=re.findall(r"^(?:INVARIANTS?|PROPERTY) (.+)$", config, re.M))
        if profile == "Extended":
            results[name]["constants"] = dict(re.findall(r"^CONSTANT (\w+) = (.+)$", config, re.M))
            results[name]["view"] = re.findall(r"^VIEW (.+)$", config, re.M)
    return out


def counterexample(scenario):
    config = f"""INIT Start
NEXT Attempt
CONSTANT Capacity = 2
CONSTANT StallReply = FALSE
CONSTANT AllowFailure = TRUE
CONSTANT Scenario = "{scenario}"
INVARIANT Safety
INVARIANT EveryInputAccepted
CHECK_DEADLOCK FALSE
"""
    check(scenario, "SshRequestInputs", config, expected="EveryInputAccepted", dump=True)
    work = ROOT / profile / scenario
    states = json.loads((work / "trace.json").read_text())["counterexample"]["state"]
    if len(states) < 2 or states[0][1]["input"] != "Init":
        raise ValueError(f"{scenario}: missing initial state or attempt")
    # Use the model's replied IDs, never infer the recipient from submission order.
    results = {}
    steps = []
    for step, (_, state) in enumerate(states[1:], start=1):
        op = state["input"]
        if state["rejected"] != (step == len(states) - 1):
            raise ValueError(f"{scenario}: expected exactly one terminal rejection")
        if not state["rejected"] and op in ("Success", "Failure"):
            results[state["replied"][-1]] = op + str(step) if op == "Success" else op
        slots = []
        for i in state["registered"]:
            if i in state["waiting"]:
                slots.append("Pending")
            elif i in state["replied"]:
                slots.append(results[i])
            elif state["closed"] and i in state["done"]:
                slots.append("Closed")
            else:
                raise ValueError(f"{scenario}: unknown state for request {i} at step {step}")
        steps.append(" ".join([op, "reject" if state["rejected"] else "accept", *slots]))
    path = work / "request.steps"
    path.write_text("\n".join(steps) + "\n")
    return path


def comparisons(extended_pool=None):
    # Change only the implementation side. The reference and adapter stay
    # byte-for-byte identical for each baseline and its negative controls.
    def run(case):
        model, name, *mutation = case
        module = model + "Comparison"
        config = (SOURCE / (module + ".cfg")).read_text()
        if name == "SshComparisonFull":
            config = config.replace("VIEW ComparisonView", "")
        elif extended_pool is not None:
            config = config.replace("MaxChannels = 1", "MaxChannels = 2")
            config = config.replace("Capacity = 2", "Capacity = 3")
        files = {}
        expected = None
        if mutation:
            expected, before, after = mutation
            filename = "SshRequests.tla" if model == "Global" else model + "ClientStateMachineGenerated.tla"
            original = (SOURCE / filename).read_text()
            if original.count(before) != 1:
                raise ValueError(f"Stale comparison mutation {name}")
            files[filename] = original.replace(before, after)
        check(name, module, config, files=files, expected=expected)

    if extended_pool is not None:
        cases = [("Ssh", "SshComparisonFull"), ("Ssh", "SshComparison"), ("Global", "GlobalComparison")]
        return [extended_pool.submit(run, case) for case in cases]

    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(run, [(m, m + "Comparison") for m in ("Ssh", "Global", "Sftp")]))
        # Removing a disjunct leaves the action definition intact. Looking at
        # the table or checking invariants only on taken steps would miss it.
        cases = [
            ("Global", "missing-global-reply", "Required",
             r"~StallReply /\ i \in waiting", r"~StallReply /\ i \in waiting /\ i \in Local"),
            ("Global", "discard-cancelled", "Allowed",
             "UNCHANGED <<queue, waiting, done, closed, registered, selected, arrived, replied>>",
             "queue' = <<>> /\\ UNCHANGED <<waiting, done, closed, registered, selected, arrived, replied>>"),
            ("Ssh", "missing-global-send", "Required", r"    \/ SEND_GLOBAL_REQUEST" + "\n", ""),
            ("Ssh", "global-wrong-result", "Allowed",
             '{"CompleteGlobalRequestSuccess"}', '{"CompleteGlobalRequestFailure"}'),
            ("Ssh", "missing-open", "Required", r"    \/ OPEN_CHANNEL" + "\n", ""),
            ("Ssh", "eof-wrong-direction", "Allowed",
             '<<"OPEN", "ReceiveEof", "REMOTE_EOF">>', '<<"OPEN", "ReceiveEof", "LOCAL_EOF">>'),
            ("Ssh", "missing-late-eof", "Allowed",
             '    <<"CLOSE_SENT", "ReceiveEof", "CLOSE_SENT">>,\n', ""),
            ("Ssh", "missing-timer", "Required", r"    \/ TIMER_REKEY" + "\n", ""),
            ("Ssh", "missing-kex", "Required", r"    \/ RECEIVE_KEX_DH_REPLY" + "\n", ""),
            ("Ssh", "missing-auth", "Required", r"    \/ AUTHENTICATION_SUCCESS" + "\n", ""),
            ("Ssh", "early-global", "Allowed",
             "SEND_GLOBAL_REQUEST ==\n" + r'    /\ state \in {"Authenticated"}',
             "SEND_GLOBAL_REQUEST ==\n" + r'    /\ state \in {"Authenticated","AuthenticationReady"}'),
            ("Ssh", "wrong-resume", "Allowed", "state' = history", 'state\' = "AuthenticationReady"'),
            ("Sftp", "missing-read", "Required", r"    \/ ReadFileOp" + "\n", ""),
            ("Sftp", "premature-close", "Allowed",
             'handles[activeHandle\'] \\in {"OpenFile", "OpenDir"}',
             'handles[activeHandle\'] \\in {"PendingFile", "OpenFile", "OpenDir"}'),
            ("Sftp", "retain-failed-open", "Allowed",
             "requestHandles' = [requestHandles EXCEPT ![activeRequest'] = 0]", "requestHandles' = requestHandles"),
            ("Sftp", "misroute-data", "Allowed",
             'effects\' = {"DELIVER_DATA"}', 'effects\' = {"DELIVER_NAME"}'),
        ]
        list(pool.map(run, cases))


def flow_models(extended=False):
    module = "SshChannelFlow"
    base = (SOURCE / (module + ".cfg")).read_text()
    if extended:
        check("flow-inbound-4", module, base.replace("MaxInputs = 3", "MaxInputs = 4"))
        duplex = base.replace('"Inbound"', '"Duplex"').replace("MaxInputs = 3", "MaxInputs = 2")
        check("flow-duplex", module, duplex)
        return

    def direction(side):
        config = base.replace('"Inbound"', f'"{side}"')
        name = "flow-" + side.lower()
        check(name, module, config)
        check(name + "-stall", module, config.replace("Stall = FALSE", "Stall = TRUE"), expected="Progress")
        check(name + "-witness", module, config + "INVARIANT NoDrain\n", expected="NoDrain")

    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(direction, ("Inbound", "Outbound")))

    source = (SOURCE / (module + ".tla")).read_text()
    for name, side, before, after, claim in [
        ("free-data", "Inbound", "!.available = @ - n", "!.available = @", "ReceiveSafety"),
        ("double-credit", "Inbound", "!.advertised = @ + n", "!.advertised = @ + n + n", "ReceiveSafety"),
        ("lose-tail", "Inbound", "!.queued = IF discard", "!.queued = IF sealed", "ReceiveSafety"),
        ("overgrant", "Outbound", "tx.remote + n <= MaxRemote", "TRUE", "SendSafety"),
        ("reuse-credit", "Outbound", "!.remote = @ - n", "!.remote = @", "SendSafety"),
        ("oversize", "Outbound", "Min(Packet,Min(", "Min(WriteSize,Min(", "SendSafety"),
        ("stuck-writer", "Outbound", '!.status = "Failed"', '!.status = "Waiting"', "SendSafety"),
    ]:
        if source.count(before) != 1:
            raise ValueError(f"Stale flow mutation {name}")
        config = base.replace('"Inbound"', f'"{side}"').replace("PROPERTY Progress", "")
        check(name, module, config, files={module + ".tla": source.replace(before, after)}, expected=claim)


def flow_replay():
    work = ROOT / profile
    scenarios = ("drain", "peer-close", "abort", "resume", "cancel", "eof", "closed")
    for scenario in scenarios:
        (work / (scenario + ".steps")).unlink(missing_ok=True)
    subprocess.run([java, "-cp", classpath[0], "org.connectbot.sshlib.client.ChannelFlowRecording", work],
                   check=True, timeout=90)

    def run(scenario, steps, suffix="", expected_pc=None):
        rows = []
        for line in steps:
            if not re.fullmatch(r"[A-Za-z]+ (Out|Err|-) [0-9]+ [0-9]+", line):
                raise ValueError(f"Invalid channel flow observation {line}")
            op, stream, token, size = line.split()
            rows.append(f'<<"{op}","{stream}",{token},{size}>>')
        module = ("---- MODULE FlowRecording ----\nEXTENDS SshChannelFlowReplay\n"
                  + "Recorded == <<\n" + ",\n".join(rows) + "\n>>\n====\n")
        config = f"""INIT Start
NEXT Advance
CONSTANT Steps <- Recorded
CONSTANT Scenario = "{scenario}"
CONSTANT MaxInputs = 4
CONSTANT Direction = "Replay"
CONSTANT Stall = FALSE
INVARIANT ReceiveSafety
INVARIANT SendSafety
INVARIANT CanStep
INVARIANT Complete
CHECK_DEADLOCK FALSE
"""
        out = check(scenario + suffix, "FlowRecording", config, files={"FlowRecording.tla": module},
                    expected="CanStep" if expected_pc is not None else None)
        if expected_pc is not None and int(re.findall(r"\bpc = (\d+)", out)[-1]) != expected_pc:
            raise ValueError(f"{scenario + suffix}: expected rejection at {steps[expected_pc]}")

    for scenario in scenarios:
        rows = (work / (scenario + ".steps")).read_text().splitlines()
        run(scenario, rows)
        if scenario == "drain":
            i = rows.index("Read Out 1 1")
            run(scenario, rows[:i] + ["Read Out 3 2"] + rows[i + 1:], "-wrong-head", i)
            run(scenario, rows[:i + 1] + ["Credit - 0 1"] + rows[i + 1:], "-early-credit", i + 1)
        if scenario == "resume":
            i = rows.index("Chunk - 1 2")
            run(scenario, rows[:i] + ["Chunk - 1 3"] + rows[i + 1:], "-oversize", i)
        if scenario == "cancel":
            i = rows.index("Grant - 0 3") + 1
            run(scenario, rows[:i] + ["Chunk - 1 2"] + rows[i:], "-late-write", i)


def reference(size):
    check(f"reference-{size}", CLIENT, BASE.replace("VIEW ModelView", "")
          .replace("MaxChannels = 2", f"MaxChannels = {size}"))


def progress_cases(size):
    for model, stall in [("SshRequests", "StallReply"), ("SshWriter", "StallWriter")]:
        config = f"""SPECIFICATION Spec
CONSTANT Capacity = {size}
CONSTANT {stall} = FALSE
CONSTANT AllowFailure = TRUE
INVARIANT Safety
PROPERTY Progress
CHECK_DEADLOCK FALSE
"""
        yield partial(check, model, model, config)
        success = config.replace("AllowFailure = TRUE", "AllowFailure = FALSE")
        yield partial(check, model + "-success", model, success)
        yield partial(check, model + "-stall", model, success.replace("= FALSE", "= TRUE", 1), expected="Progress")
        yield partial(check, model + "-witness", model, success + "INVARIANT NoDrain\n", expected="NoDrain")


def mutations():
    ssh = generated_mutations(CLIENT, [
        ("inverted-global", '{"CompleteGlobalRequestSuccess"}', '{"CompleteGlobalRequestFailure"}',
         "GlobalRequestEffects", "RECEIVE_GLOBAL_SUCCESS"),
        ("invalid-effect", "channelEffects' = {}\n    /\\ previousState' = state",
         "channelEffects' = {\"SEND_DATA\"}\n    /\\ previousState' = state", "NoInvalidChannelSideEffects"),
        ("pre-auth-open", r"\/ isAuthenticated)", r"\/ TRUE)", "NoChannelsBeforeAuthentication"),
        ("block-rekey-channel", 'connectionState # "Disconnected"', 'connectionState = "Authenticated"',
         "AuthenticatedRekeyChannelGuardsRemainEnabled"),
        ("global-overwrite", "channels' = channels\n", "channels' = [c \\in ChannelIDs |-> \"OPEN\"]\n",
         "GlobalOperationsPreserveChannels", "CONNECT"),
        ("spurious-disconnect-open", 'THEN "Unallocated" ELSE "CLOSED"', 'THEN "OPENING" ELSE "CLOSED"',
         "GlobalChannelMutationIsDisconnectCascade", "DISCONNECT"),
        ("early-byte-rekey", r'state \in {"Authenticated"}', r'state \in {"Authenticated", "Authenticating"}',
         "AutomaticRekeyRequiresAuthentication", "BYTE_LIMIT_REKEY"),
        ("early-timer-rekey", r'state \in {"Authenticated"}', r'state \in {"Authenticated", "AuthenticationReady"}',
         "AutomaticRekeyRequiresAuthentication", "TIMER_REKEY"),
        ("rekey-overwrite", "channels' = channels\n", "channels' = [c \\in ChannelIDs |-> \"OPEN\"]\n",
         "RekeyTransitionsPreserveChannels", "PEER_REKEY"),
        ("bad-rekey-state", "state' = \"WaitKexInit\"", "state' = state",
         "RekeyingHasSavedPostAuthenticationState", "PEER_REKEY"),
        ("data-during-kex", '{"RekeyStarted", "SendKexInit"}', '{"RekeyStarted", "SendKexInit", "SendChannelOpen"}',
         "NoHigherLayerPacketsSentDuringKex"),
        ("early-channel-effect", '{"SendUserauthRequest"}', '{"SendChannelOpen"}',
         "NoAuthenticatedEffectsBeforeAuthentication", "BEGIN_AUTHENTICATION"),
        ("early-connection-packet", 'state \\in {"Authenticated"}', 'state \\in {"AuthenticationReady"}',
         "AuthenticatedEventsAreGuarded", "AUTHORIZE_AUTHENTICATED_PACKET"),
        ("early-auth-success", 'state \\in {"Authenticating"}', 'state \\in {"AuthenticationReady"}',
         "AuthenticationSuccessIsGuarded", "AUTHENTICATION_SUCCESS"),
        ("early-auth-packet", 'state \\in {"Authenticating"}', 'state \\in {"AuthenticationReady"}',
         "AuthenticationPacketIsGuarded", "AUTHORIZE_AUTHENTICATION_PACKET"),
        ("uncleared-auth", "authRequestPending' = FALSE", "authRequestPending' = authRequestPending",
         "AuthenticationRequestResponseClearsPending", "AUTHENTICATION_FAILURE"),
        ("late-strict", "state' = \"Disconnected\"", "state' = state",
         "StrictKexInitMustBeFirst", "REJECT_STRICT_KEX_INIT_NOT_FIRST"),
        ("stale-kex-history", "nonKexBeforeInitialKexInit' = FALSE", "nonKexBeforeInitialKexInit' = TRUE",
         "AcceptedInitialKexPacketOrderClearsHistory", "RECEIVE_INITIAL_NON_STRICT_KEX_INIT"),
        ("unexpected-kex", "state' = \"Disconnected\"", "state' = state",
         "UnexpectedKexInitIsFatal", "UNEXPECTED_KEX_INIT_WAIT_KEX"),
        ("auth-without-transport", "transportKeysVerified' = transportKeysVerified",
         "transportKeysVerified' = FALSE", "AuthenticationRequiresVerifiedTransport", "AUTHENTICATION_SUCCESS"),
        ("early-close", '{"SEND_DATA"}', '{"SEND_DATA", "CLOSE_INBOUND_STREAMS"}',
         "InboundStreamsCloseOnlyOnTermination"),
        ("missed-close", '{"CLOSE_INBOUND_STREAMS"}', '{}', "InboundTerminationClosesStreams"),
        ("sibling", "![activeChannel'] = ChannelTransitionTarget(channels[activeChannel'], channelEvent')",
         "![3 - activeChannel'] = ChannelTransitionTarget(channels[activeChannel'], channelEvent')",
         "ChannelIsolation"),
        ("authentication", "authenticationEstablished' = authenticationEstablished\n", "authenticationEstablished' = TRUE\n",
         "AuthenticationStateIsMonotonic"),
        ("lost-reply", '{"DELIVER_REQUEST", "SEND_REQUEST_REPLY"}', '{"DELIVER_REQUEST"}',
         "ChannelRequestsWithReplyAreAnswered"),
        ("extra-reply", '{"DELIVER_REQUEST"}', '{"DELIVER_REQUEST", "SEND_REQUEST_REPLY"}',
         "ChannelRequestsWithoutReplyAreSilent"),
        ("ignored-eof", '<<"OPEN", "ReceiveEof", "REMOTE_EOF">>', '<<"OPEN", "ReceiveEof", "OPEN">>',
         "IndependentChannelRules"),
        ("disconnect", 'THEN "Unallocated" ELSE "CLOSED"', 'THEN "Unallocated" ELSE channels[c]',
         "DisconnectedClosesChannels"),
        ("no-reset", '"ActivateOutboundProtection", "ResetOutboundSequence", "SendNewKeys"',
         '"ActivateOutboundProtection", "SendNewKeys"', "StrictKexProtectionSwitchesResetSequenceNumbers"),
        ("rekey", "rekeying' = TRUE", "rekeying' = FALSE", "RekeyStartIsWellFormed"),
        ("wrong-resume", "state' = history", "state' = \"Authenticated\"", "RekeyCompletionIsWellFormed"),
        ("no-kex-init", '"ReceiveKexInit", "SendKexExchangeInit"', '"ReceiveKexInit"',
         "KexEventsAreStrictlySequenced"),
        ("missing-keys", "initialNewKeysActive' = TRUE", "initialNewKeysActive' = FALSE",
         "UserAuthenticationRequiresInitialNewKeys"),
        ("missing-transport", "transportKeysVerified' = TRUE", "transportKeysVerified' = FALSE",
         "NewKeysRequiresVerifiedTranscript"),
        ("strict-ignore", 'effects\' = {"Disconnect", "SendProtocolError"}', 'effects\' = {"Disconnect"}',
         "StrictInitialKexRejectsNonKexPackets"),
        ("pending-auth", "authRequestPending' = TRUE", "authRequestPending' = FALSE",
         "AuthenticationRequestIsGuarded"),
    ])
    ssh |= generated_mutations(CLIENT, [
        ("invalid-transport", 'inboundPacket \\in {"ServiceAccept"}\n              /\\ inboundTransportValid',
         'inboundPacket \\in {"ServiceAccept"}', "ProtectedHostilePacketsRequireTransportAuthentication"),
        ("wrong-role", 'inboundPacket \\in {"ServiceAccept"}',
         'inboundPacket \\in {"ServiceAccept", "ClientServiceRequest"}', "HostileClientRolePacketsNeverAdvance"),
        ("ignored-rejection", 'ELSE {"SendUnimplemented"}', 'ELSE {}',
         "RejectedHostilePacketsDoNotEstablishSecurity"),
    ], profile="HostilePeer")
    # checkSshStateMachineUnsafeProofTla independently disables proof verification.
    require_controls(CLIENT, ssh | {"HostileKexReplyRequiresPossessionProof"})
    sftp = generated_mutations("SftpClientStateMachine", [
        ("premature-open", 'AllocateHandle ==\n    /\\ state = "READY"\n    /\\ state\' = "READY"',
         'AllocateHandle ==\n    /\\ state = "WAIT_VERSION"\n    /\\ state\' = state',
         "NoOperationsBeforeInitialization"),
        ("leak-handle", 'THEN "Unallocated" ELSE "Closed"', 'THEN "Unallocated" ELSE handles[h]',
         "ClosedSessionClosesHandles"),
        ("read-directory", 'handles[activeHandle\'] = "OpenFile"', 'handles[activeHandle\'] = "OpenDir"',
         "HandleTypeOKAndOperationsGuarded"),
        ("wrong-handle", "![requestHandles[r]]", "![3 - requestHandles[r]]", "HandleIsolation"),
        ("wrong-request", '![r] = "None"', '![3 - r] = "None"', "RequestCorrelationAndNonInterference"),
        ("wrong-response", 'pendingRequests[activeRequest\'] = "PendingRead"',
         'pendingRequests[activeRequest\'] = "PendingWrite"', "ResponseSemanticMatching"),
        ("no-promotion", 'THEN "OpenFile" ELSE "OpenDir"', 'THEN "PendingFile" ELSE "PendingDir"',
         "HandlePromotionSafety"),
    ])
    require_controls("SftpClientStateMachine", sftp)
    for model, stall, name, before, after in [
        ("SshRequests", "StallReply", "lifo", "Append(queue,i)", r"<<i>> \o queue"),
        ("SshRequests", "StallReply", "drop-cancelled", r"waiting' = waiting \cup {i}",
         r"waiting' = (waiting \ cancelled) \cup {i}"),
        ("SshWriter", "StallWriter", "gate-bypass", "~gate \\/ pending[j] > Capacity", "TRUE"),
        ("SshWriter", "StallWriter", "early-receipt", r"Members(active) \subseteq sent", "TRUE"),
        ("SshWriter", "StallWriter", "fail-settled", r"failed' = Admitted \ settled", "failed' = Admitted"),
    ]:
        filename = model + ".tla"
        original = (SOURCE / filename).read_text()
        if original.count(before) != 1:
            raise ValueError(f"Stale mutation {name}")
        config = f"""SPECIFICATION Spec
CONSTANT Capacity = 2
CONSTANT {stall} = FALSE
CONSTANT AllowFailure = TRUE
INVARIANT Safety
CHECK_DEADLOCK FALSE
"""
        check(name, model, config, expected="Safety", files={filename: original.replace(before, after)})


def generated_mutations(model, changes, profile=""):
    filename = model + "Generated.tla"
    original = (SOURCE / filename).read_text()
    base = (SOURCE / (model + profile + ".cfg")).read_text()
    if profile == "HostilePeer":
        # Only inject the two classes needed for these negative witnesses.
        # Positive profiles still explore the entire packet alphabet.
        original = original.replace(r"inboundPacket' \in PacketClasses",
                                    r"""inboundPacket' \in {"ServiceAccept","ClientServiceRequest"}""")

    def run(change):
        name, before, after, invariant, *scope = change
        target = original
        if scope:
            start = original.index("\n" + scope[0] + " ==\n")
            target = original[start:original.index("\n\n", start)]
        if before not in target or f"INVARIANT {invariant}\n" not in base:
            raise ValueError(f"Stale mutation {name}")
        mutated = original.replace(target, target.replace(before, after))
        for mode in ("projected", "full"):
            config = base.split("INVARIANT")[0] + f"INVARIANT {invariant}\nCHECK_DEADLOCK FALSE\n"
            if mode == "full":
                config = config.replace("VIEW ModelView", "")
            check(name + "-" + mode, model, config, expected=invariant, files={filename: mutated})

    # Each job has its own working directory. Limit CI to two concurrent TLC heaps.
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(run, changes))
    return {change[3] for change in changes}


def require_controls(model, covered):
    config = (SOURCE / (model + ".cfg")).read_text()
    claims = set(re.findall(r"^INVARIANT (\w+)", config, re.M)) - {"TypeOK"}
    if claims != covered:
        raise ValueError(f"{model} mutation coverage mismatch: {sorted(claims ^ covered)}")


def replay(scenario, events, suffix="", expected=None, *, event_index=None):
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
          files={"Recording.tla": fixture}, event_index=event_index)


def refinement(name, scenario, steps, expected):
    writer = scenario in ("batch", "blocked")
    model, stall = ("SshWriter", "StallWriter") if writer else ("SshRequests", "StallReply")
    module = f"""---- MODULE Correspondence ----
EXTENDS {model}Refinement
Recorded == <<
{steps}
>>
====
"""
    config = f"""INIT Start
NEXT Advance
CONSTANT Steps <- Recorded
CONSTANT Capacity = 2
CONSTANT {stall} = FALSE
CONSTANT AllowFailure = TRUE
CONSTANT Blocked = {str(scenario in ("blocked", "disconnect")).upper()}
INVARIANT Safety
INVARIANT StateMatches
INVARIANT CanStep
CHECK_DEADLOCK FALSE
"""
    invariant, action = expected or (None, None)
    out = check(name, "Correspondence", config, expected=invariant, files={"Correspondence.tla": module})
    if expected:
        # CanStep rejects the next operation. StateMatches checks its post-state.
        pc = int(re.findall(r"\bpc = (\d+)", out)[-1])
        index = pc if invariant == "CanStep" else pc - 1
        rows = steps.splitlines()
        if not 0 <= index < len(rows) or not rows[index].startswith(f'<<"{action}",'):
            raise ValueError(f"{name}: expected {invariant} at {action}, got pc={pc}")


def swapped(events, kind):
    first, second = [i for i, row in enumerate(events) if row.startswith(kind + " ")]
    altered = events.copy()
    altered[first], altered[second] = events[second], events[first]
    return altered


def lifecycle_controls(events):
    reversed_replies = swapped(events, "GlobalReply")
    replay("lifecycle", reversed_replies, "-lifo", "ValidEvent")
    reply = next(i for i, row in enumerate(events) if row.startswith("GlobalReply "))
    replay("lifecycle", events[:reply] + events[reply + 1:], "-lost-global", "ValidEvent", event_index=reply + 1)
    first, second = [i for i, row in enumerate(events) if row.startswith("Data ")]
    if not events.index("Open 0 0") < first < events.index("LocalClose 0 0") < second:
        raise ValueError("Expected deliveries before and after sibling close")
    for i, name in [(first, "open"), (second, "closed")]:
        altered = events.copy()
        _, packet, channel = events[i].split()
        if channel != "1":
            raise ValueError("Expected delivery to channel 1")
        altered[i] = f"Data {packet} 0"
        if name == "closed":
            # Make the parsed recipient agree so only the lifecycle rejects delivery.
            altered[events.index(f"Recipient {packet} 1")] = f"Recipient {packet} 0"
        replay("lifecycle", altered, "-wrong-" + name, "ValidEvent", event_index=i + 1)
    replay("lifecycle", events[:first] + events[first + 1:], "-dropped", "ValidEvent", event_index=first + 1)
    for kind in ("Recipient", "InboundKeys", "OutboundKeys", "Authenticated"):
        i = next(i for i, row in enumerate(events) if row.startswith(kind + " "))
        replay("lifecycle", events[:i] + events[i + 1:], "-missing-" + kind, "ValidEvent")
    replay("lifecycle", events[:second] + [events[second]] + events[second:], "-duplicate", "ValidEvent",
           event_index=second + 2)
    replay("lifecycle", swapped(events, "Data"), "-packet-id", "ValidEvent", event_index=first + 1)


def mutant(name, module, config, original, replacement, invariant):
    source = (SOURCE / (module + ".tla")).read_text()
    if source.count(original) != 1:
        raise ValueError(f"Missing or ambiguous mutation site for {name}")
    check(name, module, config, files={module + ".tla": source.replace(original, replacement)},
          expected=invariant)


def contract_cases():
    decisions = """INIT Init
NEXT Next
INVARIANTS DeadlineSafety ForwardSafety BannerSafety CertificateSafety FrameSafety TrustSafety AgentSafety FactorSafety
CHECK_DEADLOCK FALSE
"""
    yield partial(check, "admission", "SshAdmission", decisions)
    for goal in ("NoForward", "NoUnlimited", "NoBanner", "NoCertificate", "NoFrame", "NoSftpFrame", "NoTrust", "NoAgent", "NoFactor"):
        yield partial(check, goal, "SshAdmission", decisions + "INVARIANT " + goal, expected=goal, dump=True)
    for name, before, after, prop in [
        ("revoked-cert", r"revoked \/ ~ca", "~ca", "CertificateSafety"),
        ("premature-ack", r"cancelled \/ ~confirmed", "cancelled", "ForwardSafety"),
        ("deadline-disabled", r"finite /\ expired", "expired", "DeadlineSafety"),
        ("long-version", "total <= 255", "total <= 256", "BannerSafety"),
        ("oversize-frame", "6..35000", "6..35001", "FrameSafety"),
        ("oversize-sftp", "1..262144", "1..262145", "FrameSafety"),
        ("skip-integrity", r"~intact \/ ~fields", "~fields", "FrameSafety"),
        ("skip-possession", "IF ~proof", "IF FALSE", "TrustSafety"),
        ("ignore-policy", r"~common \/ ~allowed", "~common", "TrustSafety"),
        ("unproven-update", "update /\\ updateProof", "update", "TrustSafety"),
        ("unbound-agent", r"~hostbound \/ ~matches", "~hostbound", "AgentSafety"),
        ("hidden-key", r"~exposed \/ ~path", "~path", "AgentSafety"),
        ("withdrawn-factor", r"~offered \/ ~configured", "~configured", "FactorSafety"),
        ("answer-aborted", "IF aborted", "IF FALSE", "FactorSafety"),
    ]:
        yield partial(mutant, name, "SshAdmission", decisions, before, after, prop)

    services = "SPECIFICATION Spec\nINVARIANT Safety\nCHECK_DEADLOCK FALSE\n"
    yield partial(check, "services", "SshServices", services + "PROPERTY Progress")
    for goal in ("NoSession", "NoLate"):
        yield partial(check, goal, "SshServices", services + "INVARIANT " + goal, expected=goal, dump=True)
    yield partial(mutant, "overwrite-exit", "SshServices", services, "IF exit = 0", "IF TRUE", "Safety")
    yield partial(mutant, "overwrite-ext", "SshServices", services, "IF offers = <<>> THEN b", "IF TRUE THEN b", "Safety")
    yield partial(mutant, "foreign-pong", "SshServices", services, "matched' = same", "matched' = TRUE", "Safety")
    yield partial(mutant, "late-open", "SshServices", services + "PROPERTY Progress",
           'IF link = "Cancelled" THEN "Retired"', 'IF FALSE THEN "Retired"', "Progress")

    yield partial(check, "channel-reply", "SshChannelReply", services + "PROPERTY Progress")
    for goal in ("NoLateSuccess", "NoRefusal", "NoPendingClose", "NoCancelledReply"):
        yield partial(check, goal, "SshChannelReply", services + "INVARIANT " + goal, expected=goal, dump=True)
    yield partial(mutant, "exec-overwrite", "SshChannelReply", services,
           "caller' = slot", "caller' = (IF shutdown THEN \"Closed\" ELSE slot)", "Safety")
    yield partial(mutant, "exec-cleanup", "SshChannelReply", services + "PROPERTY Progress",
           "Resume ==\n", "Resume ==\n    /\\ ~saturated\n", "Progress")
    yield partial(mutant, "exec-unsettled", "SshChannelReply", services,
           'THEN "Closed" ELSE slot', 'THEN "Pending" ELSE slot', "Safety")

    yield partial(check, "buffered-reply", "SshBufferedReplies", services + "PROPERTY Progress")
    for goal in ("NoPremature", "NoDuplicate", "NoStale", "NoDelayed"):
        yield partial(check, "Buffer" + goal, "SshBufferedReplies", services + "INVARIANT " + goal, expected=goal, dump=True)
    for name, before, after in (
        ("premature", r"selected /\ owner \notin Claimed", r"owner \notin Claimed"),
        ("duplicate", r"owner \notin Claimed", "TRUE"),
        ("stale", "Head(held).id = owner", "TRUE"),
        ("discard", "accept == selected", "accept == FALSE"),
        ("cancel-drop", "UNCHANGED <<owner,selected,gated,held,result,audit>>",
         r"held' = <<>> /\ UNCHANGED <<owner,selected,gated,result,audit>>"),
        ("wrong-bit", "IF Head(held).success", "IF ~Head(held).success"),
    ):
        yield partial(mutant, "buffer-" + name, "SshBufferedReplies", services, before, after, "Safety")
    yield partial(mutant, "buffer-cancel", "SshBufferedReplies", services + "PROPERTY Progress",
           "Drain ==\n", "Drain ==\n    /\\ ~cancelled\n", "Progress")

    yield partial(check, "agent", "SshAgentWorker", services + "PROPERTY Progress")
    for goal in ("NoAnswer", "NoFailure", "NoCancel"):
        yield partial(check, goal, "SshAgentWorker", services + "INVARIANT " + goal, expected=goal, dump=True)
    yield partial(mutant, "agent-after-close", "SshAgentWorker", services,
           'THEN stage ELSE "Cancelled"', 'THEN stage ELSE stage', "Safety")
    yield partial(mutant, "agent-ignore-failure", "SshAgentWorker", services, "IF providerFailed", "IF FALSE", "Safety")
    yield partial(mutant, "agent-write-failure", "SshAgentWorker", services, "closed' = failure", "closed' = FALSE", "Safety")

    yield partial(check, "service-cycle", "SshSustained",
          'SPECIFICATION Spec\nCONSTANT Fault = "None"\nINVARIANTS Safety NoService',
          expected="NoService", dump=True)

    epochs = "SPECIFICATION Spec\nINVARIANT Safety\nCHECK_DEADLOCK FALSE\n"
    yield partial(check, "epochs", "KeyEpochs", epochs + "PROPERTY Progress")
    for goal in ("NoOverlap", "NoTransfer", "NoDiscard"):
        yield partial(check, "Epoch" + goal, "KeyEpochs", epochs + "INVARIANT " + goal, expected=goal, dump=True)
    for name, before, after in (
        ("overwrite-stage", "k.staged = tx.epoch", "TRUE"),
        ("early-switch", "k.returned > tx.epoch", "k.sent > tx.epoch"),
        ("lose-gate", "!.gates = @ - 1", "!.gates = 0"),
        ("send-reset", "IF strict THEN 0 ELSE tx.pos", "tx.pos"),
        ("receive-reset", "IF strict THEN 0 ELSE rx.pos + 1", "rx.pos + 1"),
        ("early-dispatch", "rx.epoch = packet.target", "TRUE"),
        ("lost-discard", "tx' = [tx EXCEPT !.pending = FALSE]", "tx' = tx"),
    ):
        yield partial(mutant, "epoch-" + name, "KeyEpochs", epochs, before, after, "Safety")
    yield partial(mutant, "epoch-stall", "KeyEpochs", epochs + "PROPERTY Progress",
           "k.returned < k.sent", "FALSE", "Progress")

    ids = "INIT Init\nNEXT Next\nINVARIANT Safety\nCHECK_DEADLOCK FALSE\n"
    yield partial(check, "identifiers", "SftpIdentifiers", ids)
    for goal in ("NoFull", "NoLate"):
        yield partial(check, "Id" + goal, "SftpIdentifiers", ids + "INVARIANT " + goal, expected=goal, dump=True)
    yield partial(mutant, "recycle", "SftpIdentifiers", ids, "Len(issued) < Limit", "Len(issued) <= Limit", "Safety")
    yield partial(mutant, "alias", "SftpIdentifiers", ids, "dst == slots[issued[origin]]",
           "dst == slots[(issued[origin]+1) % Limit]", "Safety")

    settlement = "SPECIFICATION Spec\nINVARIANT Correlation\nCHECK_DEADLOCK FALSE\n"
    yield partial(check, "sftp", "SftpSettlement", settlement + "PROPERTY Progress")
    for goal in ("NoOverlap", "NoBuffered", "NoBlocked"):
        yield partial(check, goal, "SftpSettlement", settlement + "INVARIANT " + goal, expected=goal, dump=True)
    yield partial(mutant, "sftp-waiter", "SftpSettlement", settlement, "waiting' = {}", "waiting' = waiting", "Correlation")
    yield partial(mutant, "sftp-early", "SftpSettlement", settlement, r"i \in written /\ inbox[i]", "inbox[i]", "Correlation")
    yield partial(mutant, "sftp-late", "SftpSettlement", settlement, r"IF i \in Pending THEN [inbox",
           "IF TRUE THEN [inbox", "Correlation")
    yield partial(mutant, "sftp-stall", "SftpSettlement", settlement + "PROPERTY Progress",
           "Deliver(i) == i", "Deliver(i) == FALSE /\\ i", "Progress")


def system_models():
    pipeline = """SPECIFICATION Run
CONSTANTS Capacity = 2 StallReply = FALSE AllowFailure = TRUE
CHECK_DEADLOCK FALSE
INVARIANTS Consistent Outcomes
"""
    forwarding = "SPECIFICATION Spec\nCHECK_DEADLOCK FALSE\nINVARIANT Safety\n"

    def composition():
        check("pipeline", "SshPipeline", pipeline + "PROPERTY Drain")
        for goal in ("NoBufferedCancel", "NoWriteFailure"):
            check(goal, "SshPipeline", pipeline + "INVARIANT " + goal, expected=goal, dump=True)
        mutant("early-reply", "SshPipeline", pipeline, "ClaimThrough(i,Len(selected))",
               "ClaimThrough(i,Len(registered))", "Consistent")
        mutant("leaked-permit", "SshPipeline", pipeline, r"permits + Cardinality(failed' \cap Global)",
               "permits", "Outcomes")
        mutant("lost-outcome", "SshPipeline", pipeline, "rejected' = waiting",
               r"rejected' = waiting \ {2}", "Outcomes")

    def resources():
        check("forwarding", "SshForwarding", forwarding + "PROPERTY Progress")
        check("reuse", "SshForwarding", forwarding + "INVARIANT NoReuse", expected="NoReuse", dump=True)
        mutant("stale-retirement", "SshForwarding", forwarding, "owner' = owner", "owner' = 0", "Safety")
        mutant("cancelled-handoff", "SshForwarding", forwarding,
               r'phase = "Handoff" /\ id \notin cancelled', 'phase = "Handoff"', "Safety")
        mutant("lost-adjustment", "SshForwarding", forwarding, "sent' = sent \\cup {j}", "sent' = sent", "Safety")
        mutant("free-write", "SshForwarding", forwarding, "credit' = credit - 1", "credit' = credit", "Safety")
        for fault in ("None", "Priority", "Reader", "Livelock"):
            check("sustained-" + fault, "SshSustained",
                  f'SPECIFICATION Spec\nCONSTANT Fault = "{fault}"\nINVARIANT Safety\nPROPERTY Progress',
                  expected=None if fault == "None" else "Progress")

    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(lambda run: run(), (composition, resources)))


def system_inputs():
    work = ROOT / profile
    goals = {
        "Transport": ("NoRetry", "NoByteRekey", "NoTimerRekey", "NoStrictError", "NoDH", "NoGEX"),
        "Channel": ("NoLocal", "NoRemote", "NoBoth", "NoClose", "NoClosed"),
        "Window": ("NoRecovery", "NoResume"),
        "Sftp": ("NoFile", "NoRefusal"),
    }

    def witness(pair):
        kind, goal = pair
        config = "INIT Start\nNEXT Next\n"
        if kind == "Transport":
            method = {"NoDH": "DH", "NoGEX": "GEX"}.get(goal, "ECDH")
            config += f'CONSTANT Method = "{method}"\n'
        if kind == "Window":
            config = ('INIT Start\nNEXT Step\nCONSTANTS Direction = "Inbound" MaxInputs = 3 Stall = FALSE\n'
                      'INVARIANT ReceiveSafety\n')
            if goal == "NoResume":
                config = config.replace("Step", "Outbound").replace("Inbound", "Outbound").replace("ReceiveSafety", "SendSafety")
        check(goal, kind + "Witness", config + f"CHECK_DEADLOCK FALSE\nINVARIANT {goal}",
              expected=goal, dump=True)
        trace = json.loads((work / goal / "trace.json").read_text())["counterexample"]["state"]
        if len(trace) < 2:
            raise ValueError(f"{goal}: expected a nonempty witness")
        return kind, [s for _, s in trace]

    with ThreadPoolExecutor(max_workers=2) as pool:
        return list(pool.map(witness, [(k, g) for k in goals for g in goals[k]]))


def system_replay():
    directory = ROOT / profile
    paths = []
    covered = set()
    commands = None
    counts = {True: 0, False: 0}

    def csv(values):
        return ",".join(sorted(values)) or "-"

    for index, (kind, states) in enumerate(system_inputs()):
        rows = []
        prefix = []
        for state in states:
            if kind == "Channel":
                if state["op"] != "Start":
                    prefix.append(state["op"])
                if state["phase"] in covered:
                    continue
                covered.add(state["phase"])
                menu = {item[0] for item in state["menu"]}
                if commands is None:
                    commands = menu
                if len(menu) != 13 or commands != menu or len(state["menu"]) != len(menu):
                    raise ValueError(f"Incomplete channel menu for {state['phase']}")
                for op, accepted, phase, effects in state["menu"]:
                    counts[accepted] += 1
                    rows.append((",".join(prefix) or "-", state["phase"], op, accepted, phase, csv(effects)))
            elif kind == "Transport":
                op, effects = state["label"]
                t = state["t"]
                rows.append((op, t["phase"], t["pending"], t["exchange"], t["strict"],
                             csv(effects), csv(state["denied"])))
            elif kind == "Window":
                rx = state["rx"]
                rows.append((*state["op"], rx["available"], rx["due"], state["tx"]["remote"]))
            elif kind == "Sftp":
                rows.append(state["label"])
        if not rows:
            raise ValueError(f"No inputs for {kind}")
        path = directory / f"{kind}-{index}.steps"
        path.write_text("".join(" ".join(map(str, row)) + "\n" for row in rows))
        paths.append(path)
    if counts != {True: 42, False: 49}:
        raise ValueError(f"Review changed channel acceptance coverage {counts}")
    if covered != {"OPENING", "OPEN", "REMOTE_EOF", "LOCAL_EOF", "BOTH_EOF", "CLOSE_SENT", "CLOSED"}:
        raise ValueError(f"Missing channel phases in {covered}")
    subprocess.run([java, "-cp", classpath[0], "org.connectbot.sshlib.protocol.SystemReplay",
                    *paths], check=True, timeout=60)


TRACE_SCENARIOS = ("batch", "lifecycle", "cancel", "buffered", "shutdown", "exhausted")


def replay_recording(scenario):
    events = (ROOT / "recordings" / (scenario + ".trace")).read_text().splitlines()
    replay(scenario, events)
    if scenario == "lifecycle":
        lifecycle_controls(events)
    if scenario == "cancel":
        i = next(i for i, row in enumerate(events) if row.startswith("Reply "))
        altered = events.copy()
        altered[i] = f"Reply {events[i].split()[1]} 1"
        replay(scenario, altered, "-wrong-reply", "ValidEvent")
    if scenario == "shutdown":
        i = next(i for i, row in enumerate(events) if row.startswith("Failed "))
        replay(scenario, events[:i] + events[i + 1:], "-lost-failure", "Complete")
    if scenario == "batch":
        replay(scenario, swapped(events, "Write"), "-reversed", "ValidEvent")
        replay(scenario, events[:-1], "-truncated", "Complete")
        replay(scenario, events[1:], "-missing", "ValidEvent")
        replay(scenario, events[:1] + ["Unknown 0 0"] + events[1:], "-unknown", "ValidEvent")
        altered = events.copy()
        i = next(i for i, line in enumerate(events) if line.startswith("Written "))
        j = next(i for i, line in enumerate(events) if line.startswith("Receipt "))
        altered[i], altered[j] = altered[j], altered[i]
        replay(scenario, altered, "-reordered", "ValidEvent")


if profile == "Counterexamples":
    scenarios = ("unsolicited", "duplicate", "cancelled", "late", "closed", "double-close", "premature", "double-claim")
    with ThreadPoolExecutor(max_workers=2) as pool:
        paths = list(pool.map(counterexample, scenarios))
    subprocess.run([java, "-cp", classpath[0], "org.connectbot.sshlib.client.GlobalRequestReplay",
                    *paths], check=True, timeout=60)

elif profile == "Correspondence":
    import correspondence
    results.update(correspondence.run(check, ROOT / profile, java, *classpath))
elif profile == "Contracts":
    # Each case has independent model files and its own TLC working directory.
    with ThreadPoolExecutor(max_workers=3) as workers:
        jobs = [workers.submit(case) for case in contract_cases()]
        for job in jobs:
            job.result()
elif profile == "System":
    system_replay()
    system_models()
elif profile == "Implementation":
    from kotlin_refinement import recordings

    for case in recordings(ROOT / profile, java, *classpath):
        refinement(*case)
elif profile == "ChannelFlow":
    flow_replay()
    flow_models()
elif profile == "Comparisons":
    comparisons()
elif profile == "Reference":
    reference(1)
elif profile == "Extended":
    # Share four TLC slots across the independent searches and recordings.
    # Start the largest state spaces first. All cases have isolated work dirs.
    with ThreadPoolExecutor(max_workers=4) as workers:
        jobs = [workers.submit(reference, 2), workers.submit(flow_models, True)]
        jobs.extend(comparisons(extended_pool=workers))
        jobs.extend(workers.submit(case) for case in progress_cases(3))
        jobs.extend(workers.submit(replay_recording, name) for name in (*TRACE_SCENARIOS, "overlap"))
        for job in jobs:
            job.result()
elif profile == "Traces":
    with ThreadPoolExecutor(max_workers=2) as workers:
        list(workers.map(replay_recording, TRACE_SCENARIOS))
elif profile == "Mutations":
    mutations()
elif profile == "Progress":
    with ThreadPoolExecutor(max_workers=2) as workers:
        jobs = [workers.submit(case) for case in progress_cases(2)]
        for job in jobs:
            job.result()

if not results:
    raise ValueError(f"No checks in {profile}")
evidence.write_text(json.dumps(results, indent=2, sort_keys=True) + "\n")
