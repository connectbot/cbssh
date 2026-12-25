"""Check a successful exchange and two strict rekeys on the parsed project games.

These are bounded witnesses. Reusing outputs as samples at model boundaries
checks their contexts in this execution. It does not compose security bounds.
"""
from dataclasses import dataclass, field
import hashlib
from pathlib import Path
import tempfile

from game import Blocked, Game, build_reader, read_game

VARIANTS = ("odh", "kem", "kem-pq")
LABELS = "ABCDEF"
# Independent of how the JVM selects messages and drives its test peer.
FLOWS = {"Accept": (True, "CD"), "AcceptRight": (False, "CD"),
         "PeerFirst": (True, "DC"), "PeerFirstRight": (False, "DC")}
EPOCHS = ("initial", "rekey", "rekey2")
REFUSALS = {
    "BadSignature": ("initial", "signature"),
    "BadRekeySignature": ("rekey", "signature"),
    "ChangedHost": ("rekey", "pin"),
    "BadSecondRekeySignature": ("rekey2", "signature"),
    "ChangedSecondHost": ("rekey2", "pin"),
}


class Divergence(ValueError):
    def __init__(self, where):
        self.where = where
        super().__init__(f"CryptoVerif replay mismatch at {where}")


def require(condition, where):
    if not condition:
        raise Divergence(where)


@dataclass
class Epoch:
    name: str
    secret: tuple
    digest: tuple
    sid: tuple
    trace: list[str] = field(default_factory=list)

    def seed(self, label):
        return ("seed", self.digest, label, self.sid)

    def block(self, label):
        return ("derive", self.secret, self.seed(label))

    def output(self, label):
        return ("output", self.secret, self.digest, label, self.sid)

    def context(self):
        return (("@tuple", self.digest[1], self.digest),
                ("@tuple", *(self.output(label) for label in LABELS)))


def exchange(trees, variant, previous=None, *, left=None, reject=None):
    """Execute either the key-only model or a role pair with application oracles."""
    epoch_name = EPOCHS[0] if previous is None else EPOCHS[EPOCHS.index(previous.name) + 1]
    stage = "initial" if previous is None else "rekey"
    name = ("traffic-" if left is not None else "") + stage + "-" + variant
    # The key-only and combined games run with the same symbolic cookies,
    # coins and ephemeral inputs in one epoch. Rekey draws fresh samples.
    def begin(seed):
        samples = {"skeyseed": seed, "diff_bit": left}
        if previous:
            samples["first_H"] = previous.sid
        game = Game(trees[name], name, samples, random_scope=(epoch_name, variant))
        if left is not None:
            game.call("diff_o")
        host, = game.call("Ostart")
        require(game.trusted == [host] and host == ("spkgen", seed), name + ".host")
        client, = game.call("negotiationC")
        server, = game.call("negotiationS")
        init, = game.call("key_exchange1C", server)
        return game, host, (client, server, init)

    game, host, messages = begin("pinned")
    peer = game
    if reject == "pin":
        # Change only the host identity. A client pinned to the replacement
        # key must validate this very reply before the original client sees it.
        peer, other, alternate = begin("rotated")
        require(other != host and alternate == messages, name + ".rotated")
    client, server, init = messages
    hs, server_ok, reply, *early = peer.call("key_exchange2S", "client", "server", client, init)
    require(server_ok == "Ok" and [e[0] for e in peer.events] == ["endS"], name + ".server")
    newkeys = ("concatm", "tag_newkeys", "null_string")
    if left is not None:
        require(len(early) == 1 and early[0][1] == newkeys, name + ".serverNEWKEYS")
    if reject:
        if peer is not game:
            accepted, ok, _ = peer.call("key_exchange3C", "client", "server", reply)
            require(accepted == hs and ok == "Ok" and peer.events[-1][0] == "endC", name + ".replacement")
        return refused(game, reply, reject, peer.events[0])
    hc, client_ok, next_c = game.call("key_exchange3C", "client", "server", reply)
    require(client_ok == "Ok", name + ".qualified")
    k = game.value("KC")
    require(k == game.value("KS") and (previous is None or k != previous.secret), name + ".secret")
    # Independently reconstruct the transcript from the messages delivered to the peer.
    prefix = ("exchange_prefix", "client", "server", client[1], server[1], host, init[1][2], reply[1][2][2])
    require(hs == hc == ("digest", prefix, ("string_K", k)), name + ".transcript")
    epoch = Epoch(epoch_name, k, hc, previous.sid if previous else hc)
    identity, outputs = epoch.context()
    require(game.events == [("endS", identity, outputs, 1), ("endC", identity, outputs)], name + ".agreement")
    require([(op, events) for op, events in game.calls if events] ==
            [("key_exchange2S", ["endS"]), ("key_exchange3C", ["endC"])], name + ".completion")
    for index, key in enumerate(("IVCS", "IVSS", "EKCS", "EKSS", "MKCS", "MKSS"), 1):
        require(game.value(key) == outputs[index], name + "." + key)
    epoch.trace.extend(event[0] for event in game.events)
    game.events.clear()
    require(not application_oracles(game), name + ".early")
    late = game.call("key_exchange4S", next_c)
    next_s, = (*early, *late)
    require(next_c[1] == next_s[1] == newkeys, name + ".NEWKEYS")
    if left is not None:
        require(game.events == [("InstalledS", identity, outputs)]
                and application_oracles(game) == {"WriteD", "ReadC"}, name + ".install.S")
    game.call("get_keysC", next_s)
    if left is not None:
        require(game.events == [("InstalledS", identity, outputs), ("InstalledC", identity, outputs)]
                and application_oracles(game) == {"WriteC", "WriteD", "ReadC", "ReadD"}, name + ".install.C")
    else:
        require(not game.events and not application_oracles(game), name + ".finish")
    return epoch, game


def application_oracles(game):
    return set(game.enabled).intersection({"WriteC", "WriteD", "ReadC", "ReadD"})


def refused(game, reply, reason, server_event):
    if reason != "pin":
        pad, (message, tag, (fields, key, share, signature)), coins = reply
        signature = ("sign_r", ("block_of_hash", "other"), *signature[2:])
        reply = (pad, (message, tag, (fields, key, share, signature)), coins)
    try:
        game.call("key_exchange3C", "client", "server", reply)
    except Blocked as stop:
        expected_events = [] if reason == "pin" else [server_event]
        require(stop.oracle == "key_exchange3C" and not application_oracles(game)
                and game.events == expected_events, game.name + "." + reason)
        if game.failed_tests == [("equal", game.trusted[0])]:
            cause = "pin"
        elif game.failed_tests == [("guard", ["apply", "check"])]:
            cause = "signature"
        else:
            raise Divergence(game.name + ".unexpected refusal")
        return [server_event[0], "SendNewKeysD", "Rejected." + cause]
    raise Divergence(game.name + "." + reason)


def schedule(tree, epochs):
    # Both Rekey calls must be continuations of the same Install. The typed
    # process indexes new outputs by the inner rekey and then the session.
    first = epochs[0]
    game = Game(tree, "key-schedule", {"initialK": first.secret})
    for number, epoch in enumerate(epochs):
        require(epoch.sid == first.digest, "key-schedule.sessionId")
        if number:
            prefix, oracle, indices = "new", "Rekey", (number, 1)
            game.samples["newK"] = epoch.secret
        else:
            prefix, oracle, indices = "initial", "Install", (1,)
        game.call(oracle, epoch.digest)
        extensions = [("extension", epoch.digest, epoch.block(label)) for label in "CD"]
        event = ("Schedule", 1, first.digest, epoch.digest, *map(epoch.seed, LABELS),
                 epoch.block("C"), epoch.block("D"), *extensions)
        expected = [("Initial", 1, first.digest), event] if epoch is first else [event]
        require(game.events == expected, "key-schedule." + oracle)
        epoch.trace.append(game.events[-1][0])
        game.events.clear()
        for label in LABELS:
            require(game.value(prefix + label, indices=indices) == epoch.block(label), prefix + label)
        for label, context in zip("CD", extensions):
            require(game.value(prefix + label + "2", indices=indices) == ("derive", epoch.secret, context),
                    prefix + label + "2")


def challenge(epoch, direction, position):
    payload = "request" if direction == "C" else "reply"
    left = f"{epoch.name} {payload} {position}".encode()
    return left, bytes(len(left))


def records(tree, epoch, left, order):
    game = Game(tree, "records", {"diff_bit": left, "K": epoch.secret})
    game.call("diff_o")
    ivs = game.call("Install", epoch.sid, epoch.digest)
    require(ivs == (epoch.block("A"), epoch.block("B")), "records.IV")
    return transfer(game, epoch, left, order, connected=False)


def transfer(game, epoch, left, order, *, connected):
    """Validate the concrete event arguments before projecting them to public observations."""
    trace = []
    name = game.name
    for position in range(2):
        for d in order:
            iv = "A" if d == "C" else "B"
            header = ("header", d, position)
            alternatives = challenge(epoch, d, position)
            body = alternatives[0 if left else 1]
            if connected:
                key = epoch.output(d)
                nonce = ("position", epoch.output(iv), position)
                sent, delivered = "Sent" + d, "Received" + d
                context = epoch.context()
            else:
                key = epoch.block(d)
                nonce = ("counter", epoch.block(iv), position)
                sent, delivered = "Sent", "Delivered"
                context = (1, d)
            packet, = game.call("Write" + d, position, header, *alternatives)
            require(packet == ("seal", body, header, key, nonce), name + ".Write" + d)
            fields = (*context, position, header, body)
            require(game.events == [(sent, *fields)], name + ".send." + d)
            require(game.call("Read" + d, position, header, packet) == (True,), name + ".Read" + d)
            require(game.events == [(sent, *fields), (delivered, *fields)], name + ".delivery." + d)
            actual = game.events[-1][-1]
            kind = "left" if actual == alternatives[0] else "right"
            trace.extend([f"Sent.{d}.{position}", f"Delivered.{d}.{position}.{kind}.{len(actual)}"])
            game.events.clear()
            # No second write or delivery can consume the same position.
            for op, args in (("Write", alternatives), ("Read", (packet,))):
                try:
                    game.call(op + d, position, header, *args)
                except Blocked:
                    require(not game.events, name + ".duplicate event")
                else:
                    raise Divergence(f"{name}.duplicate.{op}{d}")
    return trace


def cutover(tree, first, second, left, order):
    game = Game(tree, "cutover", {"diff_bit": left, "K0": first.secret, "K1": second.secret})
    game.call("diff_o")
    context = (first.digest, second.digest)
    require(game.call("Install", *context) == tuple(epoch.block(iv) for iv in "AB" for epoch in (first, second)),
            "cutover.IV")
    for epoch in (first, second):
        for direction in order:
            iv, suffix = ("A", "") if direction == "C" else ("B", "D")
            edge = ("Old" if epoch is first else "New") + suffix
            send = ("Send" if epoch is first else "SendNext") + suffix
            receive = ("Receive" if epoch is first else "ReceiveNext") + suffix
            header = ("header", direction, 0)
            alternatives = challenge(epoch, direction, 0)
            body = alternatives[0 if left else 1]
            packet, = game.call(send, header, *alternatives)
            require(packet == ("seal", body, header, epoch.block(direction), ("counter", epoch.block(iv), "first")), send)
            fields = (1, *(context if epoch is second else ()), header, body)
            require(game.events == [("Write" + edge, *fields)], "cutover." + send)
            game.call(receive, header, packet)
            require(game.events == [("Write" + edge, *fields), ("Read" + edge, *fields)], "cutover." + edge)
            game.events.clear()
        if epoch is first:
            packets = {}
            for d, iv, suffix in (("D", "B", "D"), ("C", "A", "")):
                packet, = game.call("SendNewKeys" + suffix)
                require(game.events == [("SwitchSend" + suffix, 1, *context)], "cutover.SendNewKeys" + suffix)
                require(packet == ("seal", "newKeys", "newKeysHeader", first.block(d),
                                   ("counter", first.block(iv), "switchAt")), "cutover.NEWKEYS" + suffix)
                packets[suffix] = packet
                game.events.clear()
            for suffix in ("", "D"):
                game.call("ReceiveNewKeys" + suffix, packets[suffix])
                require(game.events == [("SwitchRead" + suffix, 1, *context)], "cutover.switch" + suffix)
                game.events.clear()
    return [op for op, events in game.calls if any(event.startswith("Switch") for event in events)]


def compare_exchange(name, keys, live):
    require(live.trace == keys.trace[:2], name + ".roles")
    require(live.context() == keys.context(), name + ".context")


def run_traces(trees):
    traces = {}
    for variant in VARIANTS:
        epochs = []
        for name in EPOCHS:
            epoch, _ = exchange(trees, variant, epochs[-1] if epochs else None)
            require(epoch.name == name and all(epoch.secret != old.secret and epoch.digest != old.digest
                                                for old in epochs), "distinct exchanges")
            epochs.append(epoch)
        schedule(trees["key-schedule"], epochs)
        for scenario, (left, order) in FLOWS.items():
            # The one-switch game takes the first exchange hash as the old
            # context. It cannot represent a switch from one rekey to another.
            transition = cutover(trees["cutover"], epochs[0], epochs[1], left, order)
            trace = []
            previous = None
            for epoch in epochs:
                # Only the combined games consume handshake keys directly. The
                # standalone schedule and record games check the same contexts.
                live, game = exchange(trees, variant, previous, left=left)
                compare_exchange(game.name, epoch, live)
                steps = []
                for op, events in game.calls:
                    if op == "key_exchange2S":
                        steps.extend([*events, "SendNewKeysD"])
                    elif op == "key_exchange3C":
                        steps.extend([*events, epoch.trace[-1], "SendNewKeys"])
                    elif op == "key_exchange4S":
                        steps.extend(["ReceiveNewKeys", *events])
                    elif op == "get_keysC":
                        steps.extend(["ReceiveNewKeysD", *events])
                if epoch.name == "rekey":
                    require([step for step in steps if "NewKeys" in step] == transition, "cutover.order")
                game.events.clear()
                traffic = transfer(game, live, left, order, connected=True)
                require(traffic == records(trees["records"], epoch, left, order), game.name + ".records")
                if scenario == "Accept":
                    for refusal, (target, reason) in REFUSALS.items():
                        if epoch.name == target:
                            rejected = exchange(trees, variant, previous, left=left, reject=reason)
                            traces[variant + "/" + refusal] = trace + [live.name + "." + e for e in rejected]
                trace.extend(live.name + "." + step for step in [*steps, "Active", *traffic])
                previous = live
            traces[variant + "/" + scenario] = trace
    return traces


# Every entry has to block a particular successful call, with the original
# binding fragments still present. Neither a parse error nor a different failed
# oracle counts. These tests exercise the reader and the replay.
def stops():
    for variant in VARIANTS:
        for stage in ("initial", "rekey"):
            for name in (f"{stage}-{variant}", f"traffic-{stage}-{variant}"):
                yield name, "key_exchange2S", "let injbot(initCS) = unpad(m1)"
                yield name, "key_exchange3C", "let injbot(concatm(=tag_kexhybrid_reply"
                yield name, "key_exchange4S", "let injbot(nkCS) = unpad(m)"
                yield name, "get_keysC", "let injbot(nkSC) = unpad(mf)"
            traffic = f"traffic-{stage}-{variant}"
            yield traffic, "key_exchange4S", "event InstalledS(("
            yield traffic, "get_keysC", "event InstalledC(("
            for d in "CD":
                yield traffic, "Write" + d, f"if size(left{d})"
                yield traffic, "Read" + d, f"let ok(p{d}) = openPacket"
    yield "key-schedule", "Install", "event Initial(i,"
    yield "key-schedule", "Install", "event Schedule(i, sessionId, sessionId,"
    yield "key-schedule", "Rekey", "event Schedule(i, sessionId, current,"
    for d in "CD":
        yield "records", "Write" + d, "if Z(left" + d + ")"
        yield "records", "Read" + d, "let ok(p" + d + ") = openPacket"
    for oracle, event in (("Send", "WriteOld"), ("SendNewKeys", "SwitchSend"), ("SendNext", "WriteNew"),
                          ("Receive", "ReadOld"), ("ReceiveNewKeys", "SwitchRead"), ("ReceiveNext", "ReadNew")):
        for suffix in ("", "D"):
            yield "cutover", oracle + suffix, "event " + event + suffix + "(i,"


def omissions():
    for variant in VARIANTS:
        for stage in ("initial", "rekey"):
            traffic = f"traffic-{stage}-{variant}"
            for name in (f"{stage}-{variant}", traffic):
                yield name, "event endS((", "server"
                yield name, "event endC((", "agreement"
            for role in "SC":
                yield traffic, f"event Installed{role}((", "install." + role
            for d in "CD":
                yield traffic, f"event Sent{d}((", "send." + d
                yield traffic, f"event Received{d}((", "delivery." + d
    yield "key-schedule", "event Initial(i,", "Install"
    yield "key-schedule", "event Schedule(i, sessionId, sessionId,", "Install"
    yield "key-schedule", "event Schedule(i, sessionId, current,", "Rekey"
    for d in "CD":
        yield "records", f"event Sent(i, {d},", "send." + d
        yield "records", f"event Delivered(i, {d},", "delivery." + d
    for event, check in (("WriteOld", "Send"), ("ReadOld", "Old"), ("SwitchSend", "SendNewKeys"),
                         ("SwitchRead", "switch"), ("WriteNew", "SendNext"), ("ReadNew", "New")):
        for suffix in ("", "D"):
            yield "cutover", "event " + event + suffix + "(i,", check + suffix


def expect_divergence(trees, parent, changed, expected):
    try:
        run_traces({**trees, parent: changed})
    except Divergence as failure:
        if failure.where != f"{parent}.{expected}":
            raise
        return failure.where
    raise ValueError(f"Replay missed the expected divergence at {parent}.{expected}")


def verify_games(root, cases, controls):
    build_reader(root, Path(__file__).with_name("read_game.ml"))
    digests = {name: hashlib.sha256(c.model.read_bytes()).hexdigest() for name, c in cases.items()}
    trees = {name: read_game(root, c.library, c.model) for name, c in cases.items() if name not in controls}
    traces = run_traces(trees)
    divergences = {}
    for name, control in controls.items():
        case = cases[name]
        changed = read_game(root, case.library, case.model)
        divergences[name] = expect_divergence(trees, control.parent, changed, control.divergence)
    blocked, omitted = [], []
    with tempfile.TemporaryDirectory(dir=root) as directory:
        model = Path(directory) / "changed.ocv"
        for name, oracle, before in stops():
            case = cases[name]
            source = case.model.read_text()
            if source.count(before) != 1:
                raise ValueError(f"Stale blocked-path test for {name} at {before}")
            model.write_text(source.replace(before, "if false then " + before))
            changed = read_game(root, case.library, model)
            try:
                run_traces({**trees, name: changed})
            except Blocked as stop:
                if (stop.game, stop.oracle) != (name, oracle):
                    raise
                blocked.append([name, oracle, before])
            else:
                raise ValueError(f"Blocked path passed replay in {name} at {before}")
        # Keep the successful return and all subsequent oracles enabled.
        # Removing just the event must fail its specific value check.
        for name, marker, expected in omissions():
            case = cases[name]
            source = case.model.read_text()
            if source.count(marker) != 1:
                raise ValueError(f"Stale event omission test for {name} at {marker}")
            start = source.index(marker)
            model.write_text(source[:start] + source[source.index(";", start) + 1:])
            changed = read_game(root, case.library, model)
            expect_divergence(trees, name, changed, expected)
            omitted.append([name, marker, expected])
    print(f"Executed {len(traces)} composed traces and rejected {len(blocked)} blocked paths "
          f"and {len(omitted)} missing events", flush=True)
    return {"models": digests, "traces": traces, "blocked": blocked, "omitted": omitted, "divergences": divergences}


def required_trace(scenario):
    """Public trace contract independent of both the game interpreter and the client."""
    trace = []
    for epoch in EPOCHS:
        def event(step):
            trace.append(epoch + "." + step)

        event("endS")
        event("SendNewKeysD")
        if scenario in REFUSALS and epoch == REFUSALS[scenario][0]:
            event("Rejected." + REFUSALS[scenario][1])
            break
        for step in ("endC", "Schedule", "SendNewKeys", "ReceiveNewKeys", "InstalledS",
                     "ReceiveNewKeysD", "InstalledC", "Active"):
            event(step)
        left, order = FLOWS.get(scenario, FLOWS["Accept"])
        kind = "left" if left else "right"
        lengths = {"initial": {"C": 17, "D": 15}, "rekey": {"C": 15, "D": 13},
                   "rekey2": {"C": 16, "D": 14}}[epoch]
        for position in range(2):
            for d in order:
                event(f"Sent.{d}.{position}")
                event(f"Delivered.{d}.{position}.{kind}.{lengths[d]}")
    return trace


def verify_traces(replay, models, observations, profiles):
    """All variants, normal clients and instrumented clients must match in order."""
    require(replay["models"] == models, "proved and executed model digests")
    require(replay["blocked"] == list(map(list, stops())), "blocked paths")
    require(replay["omitted"] == list(map(list, omissions())), "missing events")
    traces = replay["traces"]
    scenarios = (*FLOWS, *REFUSALS)
    require(set(traces) == {v + "/" + s for v in VARIANTS for s in scenarios}, "model traces")
    # A shared omission cannot pass even if all models and clients agree.
    for scenario in scenarios:
        expected = required_trace(scenario)
        for variant in VARIANTS:
            name = f"{variant}/{scenario}"
            require(traces[name] == expected, "model trace " + name)
    for key, required in (("traces", scenarios), ("capture_traces", FLOWS)):
        trials = {f"{profile}/{scenario}" for profile in profiles for scenario in required}
        require(trials and set(observations[key]) == trials, key + " profiles")
        for name, trace in observations[key].items():
            scenario = name.split("/")[1]
            for variant in VARIANTS:
                require(trace == traces[f"{variant}/{scenario}"], f"{key} {name} vs {variant}")
