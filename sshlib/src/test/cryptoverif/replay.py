"""Check a successful exchange and one strict rekey on the parsed project games.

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


def exchange(trees, variant, previous=None):
    stage = "initial" if previous is None else "rekey"
    name = stage + "-" + variant
    samples = {"skeyseed": "pinned"}
    if previous:
        samples["first_H"] = previous.digest
    game = Game(trees[name], name, samples)
    host, = game.call("Ostart")
    require(game.trusted == [host] and host == ("spkgen", "pinned"), name + ".host")
    client, = game.call("negotiationC")
    server, = game.call("negotiationS")
    init, = game.call("key_exchange1C", server)
    hs, server_ok, reply = game.call("key_exchange2S", "client", "server", client, init)
    hc, client_ok, next_c = game.call("key_exchange3C", "client", "server", reply)
    next_s, = game.call("key_exchange4S", next_c)
    game.call("get_keysC", next_s)
    require(client_ok == server_ok == "Ok", name + ".qualified")
    require(next_c[1] == next_s[1] == ("concatm", "tag_newkeys", "null_string"), name + ".NEWKEYS")
    k = game.value("KC")
    require(k == game.value("KS") and (previous is None or k != previous.secret), name + ".secret")
    # Independently reconstruct the transcript from the messages delivered to the peer.
    prefix = ("exchange_prefix", "client", "server", client[1], server[1], host, init[1][2], reply[1][2][2])
    require(hs == hc == ("digest", prefix, ("string_K", k)), name + ".transcript")
    sid = previous.digest if previous else hc
    identity = ("@tuple", prefix, hc)
    outputs = ("@tuple", *(("output", k, hc, label, sid) for label in LABELS))
    require(game.events == [("endS", identity, outputs, 1), ("endC", identity, outputs)], name + ".agreement")
    require([(op, events) for op, events in game.calls if events] ==
            [("key_exchange2S", ["endS"]), ("key_exchange3C", ["endC"])], name + ".completion")
    for index, key in enumerate(("IVCS", "IVSS", "EKCS", "EKSS", "MKCS", "MKSS"), 1):
        require(game.value(key) == outputs[index], name + "." + key)
    return Epoch(stage, k, hc, sid, [event[0] for event in game.events])


def schedule(tree, first, second):
    game = Game(tree, "key-schedule", {"initialK": first.secret, "newK": second.secret})
    for epoch, prefix, oracle in ((first, "initial", "Install"), (second, "new", "Rekey")):
        game.call(oracle, epoch.digest)
        extensions = [("extension", epoch.digest, epoch.block(label)) for label in "CD"]
        event = ("Schedule", 1, first.digest, epoch.digest, *map(epoch.seed, LABELS),
                 epoch.block("C"), epoch.block("D"), *extensions)
        expected = [("Initial", 1, first.digest), event] if epoch is first else [event]
        require(game.events == expected, "key-schedule." + oracle)
        epoch.trace.append(game.events[-1][0])
        game.events.clear()
        for label in LABELS:
            require(game.value(prefix + label) == epoch.block(label), prefix + label)
        for label, context in zip("CD", extensions):
            require(game.value(prefix + label + "2") == ("derive", epoch.secret, context), prefix + label + "2")


def challenge(epoch, direction, position):
    payload = "request" if direction == "C" else "reply"
    left = f"{epoch.name} {payload} {position}".encode()
    return left, bytes(len(left))


def records(tree, epoch, left):
    game = Game(tree, "records", {"diff_bit": left, "K": epoch.secret})
    game.call("diff_o")
    ivs = game.call("Install", epoch.sid, epoch.digest)
    require(ivs == (epoch.block("A"), epoch.block("B")), "records.IV")
    trace = ["Active"]
    for position in range(2):
        for direction, iv in (("C", "A"), ("D", "B")):
            header = ("header", direction, position)
            alternatives = challenge(epoch, direction, position)
            body = alternatives[0 if left else 1]
            packet, = game.call("Write" + direction, position, header, *alternatives)
            expected = ("seal", body, header, epoch.block(direction), ("counter", epoch.block(iv), position))
            require(packet == expected, "records.Write" + direction)
            require(game.events == [("Sent", 1, direction, position, header, body)], "records.send." + direction)
            require(game.call("Read" + direction, position, header, packet) == (True,), "records.Read" + direction)
            fields = (1, direction, position, header, body)
            require(game.events == [("Sent", *fields), ("Delivered", *fields)], "records.delivery." + direction)
            trace.extend(f"{event}.{d}.{n}" for event, _, d, n, _, _ in game.events)
            game.events.clear()
            # A second call at the same position must take the replay guard.
            for op, args in (("Write", alternatives), ("Read", (packet,))):
                try:
                    game.call(op + direction, position, header, *args)
                except Blocked:
                    require(not game.events, "records.duplicate event")
                else:
                    raise ValueError(f"Unexpected duplicate {op}{direction} at {position}")
    return trace


def cutover(tree, first, second, left):
    game = Game(tree, "cutover", {"diff_bit": left, "K0": first.secret, "K1": second.secret})
    game.call("diff_o")
    context = (first.digest, second.digest)
    require(game.call("Install", *context) == (first.block("A"), second.block("A")), "cutover.IV")
    for epoch, send, receive, suffix in ((first, "Send", "Receive", "Old"),
                                         (second, "SendNext", "ReceiveNext", "New")):
        header = ("header", "C", 0)
        alternatives = challenge(epoch, "C", 0)
        body = alternatives[0 if left else 1]
        packet, = game.call(send, header, *alternatives)
        require(packet == ("seal", body, header, epoch.block("C"), ("counter", epoch.block("A"), "first")), send)
        fields = (1, *(context if epoch is second else ()), header, body)
        require(game.events == [("Write" + suffix, *fields)], "cutover." + send)
        game.call(receive, header, packet)
        require(game.events == [("Write" + suffix, *fields), ("Read" + suffix, *fields)], "cutover." + suffix)
        game.events.clear()
        if epoch is first:
            switch, = game.call("SendNewKeys")
            require(game.events == [("SwitchSend", 1, *context)], "cutover.SendNewKeys")
            require(switch == ("seal", "newKeys", "newKeysHeader", first.block("C"),
                               ("counter", first.block("A"), "switchAt")), "cutover.NEWKEYS")
            game.call("ReceiveNewKeys", switch)
            require(game.events == [("SwitchSend", 1, *context), ("SwitchRead", 1, *context)], "cutover.switch")
            transition = [op for op, events in game.calls if "SwitchSend" in events or "SwitchRead" in events]
            game.events.clear()
    return transition


def run_traces(trees):
    traces = {}
    for variant in VARIANTS:
        first = exchange(trees, variant)
        second = exchange(trees, variant, first)
        schedule(trees["key-schedule"], first, second)
        for left in (True, False):
            transition = cutover(trees["cutover"], first, second, left)
            trace = []
            for epoch in (first, second):
                transfers = records(trees["records"], epoch, left)
                # Initial NEWKEYS are checked in the handshake. Only the
                # rekey also has the old-key control packet in cutover.
                switch = ["SendNewKeys", "ReceiveNewKeys"] if epoch is first else transition
                steps = [*epoch.trace, *switch, *transfers]
                trace.extend(epoch.name + "." + step for step in steps)
            traces[variant + ("/left" if left else "/right")] = trace
    return traces


# Every entry has to block a particular successful call, with the original
# binding fragments still present. Neither a parse error nor a different failed
# oracle counts. These tests exercise the reader and the replay.
def stops():
    for variant in VARIANTS:
        for stage in ("initial", "rekey"):
            name = stage + "-" + variant
            yield name, "key_exchange2S", "let injbot(initCS) = unpad(m1)"
            yield name, "key_exchange3C", "let injbot(concatm(=tag_kexhybrid_reply"
            yield name, "key_exchange4S", "let injbot(nkCS) = unpad(m)"
            yield name, "get_keysC", "let injbot(nkSC) = unpad(mf)"
    yield "key-schedule", "Install", "event Initial(i,"
    yield "key-schedule", "Install", "event Schedule(i, sessionId, sessionId,"
    yield "key-schedule", "Rekey", "event Schedule(i, sessionId, current,"
    for d in "CD":
        yield "records", "Write" + d, "if Z(left" + d + ")"
        yield "records", "Read" + d, "let ok(p" + d + ") = openPacket"
    for oracle, event in (("Send", "WriteOld"), ("SendNewKeys", "SwitchSend"), ("SendNext", "WriteNew"),
                          ("Receive", "ReadOld"), ("ReceiveNewKeys", "SwitchRead"), ("ReceiveNext", "ReadNew")):
        yield "cutover", oracle, "event " + event + "(i,"


def omissions():
    for variant in VARIANTS:
        for stage in ("initial", "rekey"):
            for role in "SC":
                yield stage + "-" + variant, "event end" + role + "((", "agreement"
    yield "key-schedule", "event Initial(i,", "Install"
    yield "key-schedule", "event Schedule(i, sessionId, sessionId,", "Install"
    yield "key-schedule", "event Schedule(i, sessionId, current,", "Rekey"
    for d in "CD":
        yield "records", f"event Sent(i, {d},", "send." + d
        yield "records", f"event Delivered(i, {d},", "delivery." + d
    for event, check in (("WriteOld", "Send"), ("ReadOld", "Old"), ("SwitchSend", "SendNewKeys"),
                         ("SwitchRead", "switch"), ("WriteNew", "SendNext"), ("ReadNew", "New")):
        yield "cutover", "event " + event + "(i,", check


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


def verify_traces(replay, models, observations, profiles):
    """All variants, normal clients and instrumented clients must match in order."""
    require(replay["models"] == models, "proved and executed model digests")
    require(replay["blocked"] == list(map(list, stops())), "blocked paths")
    require(replay["omitted"] == list(map(list, omissions())), "missing events")
    traces = replay["traces"]
    require(set(traces) == {v + "/" + b for v in VARIANTS for b in ("left", "right")}, "model traces")
    # Require a complete trace even if the test peer and all models lose the same step.
    setup = ["endS", "endC", "Schedule", "SendNewKeys", "ReceiveNewKeys", "Active"]
    traffic = [f"{action}.{direction}.{n}" for n in range(2) for direction in "CD"
               for action in ("Sent", "Delivered")]
    required = [epoch + "." + step for epoch in ("initial", "rekey") for step in setup + traffic]
    for name, trace in traces.items():
        require(trace == required, "model trace " + name)
    for key in ("traces", "capture_traces"):
        require(profiles and set(observations[key]) == set(profiles), key + " profiles")
        for name, trace in observations[key].items():
            # The actual client sends the left challenge. Right uses a distinct
            # equal-length body and is exercised only by the game replay.
            for variant in VARIANTS:
                require(trace == traces[variant + "/left"], f"{key} {name} vs {variant}")
