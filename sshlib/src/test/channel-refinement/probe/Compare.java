/*
 * Copyright 2026 Kenny Root
 * SPDX-License-Identifier: Apache-2.0
 *
 * Concrete counterpart of Probe.lean. Observe actual deferred completions
 * and the state visible to the callback, with a fresh pair for each input.
 */
import java.io.PrintWriter;
import java.lang.reflect.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CancellationException;
import kotlin.Unit;
import kotlinx.coroutines.*;
import org.connectbot.sshlib.SessionExit;
import org.connectbot.sshlib.client.*;
import org.connectbot.sshlib.protocol.*;
import org.connectbot.sshlib.transport.Transport;

public final class Compare {
    static PrintWriter observations;
    static final boolean[] VALUES = {false, true};
    static final String[] NAMES = {
        "exec", "shell", "subsystem", "signal", "EXEC", "exec\0", "exec ", "", "shell界", "type"
    };
    static final Field PENDING = field(ChannelRequests.class, "pending");
    static final Field ISSUED = field(ChannelRequests.class, "issued");
    static final Field STARTING = field(ChannelRequests.class, "starting");
    static final Field STARTED = field(ChannelRequests.class, "started");
    static final Field CLOSE = field(SessionChannel.class, "closeRequested");

    static Field field(Class<?> owner, String name) {
        try {
            var f = owner.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static <T> CompletableDeferred<T> fresh() {
        return CompletableDeferredKt.CompletableDeferred((Job) null);
    }

    static void out(String tag, String state, String value, String calls) {
        observations.println(String.join("\t", tag, state, value, calls));
    }

    final ChannelRequests r = new ChannelRequests();
    final CompletableDeferred<Boolean> first = fresh(), second = fresh();
    final Throwable error = new IllegalStateException("shutdown");
    final List<String> calls = new ArrayList<>();

    String ref(Object value) {
        if (value == null) return "null";
        if (value == first) return "p1";
        if (value == second) return "p2";
        throw new AssertionError("Unexpected promise");
    }

    String state() {
        try {
            return ref(PENDING.get(r))
                    + ","
                    + ISSUED.getBoolean(r)
                    + ","
                    + STARTING.getBoolean(r)
                    + ","
                    + STARTED.getBoolean(r);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    void watch(CompletableDeferred<Boolean> p) {
        p.invokeOnCompletion(
                ex -> {
                    if (ex != null && ex != error) throw new AssertionError("Wrong failure object");
                    String arg = ex == null ? "boxed" + p.getCompleted() : "cause9";
                    calls.add(ref(p) + "/" + arg + "/" + (ex != null) + "/" + state());
                    return Unit.INSTANCE;
                });
    }

    Compare(int flags) throws IllegalAccessException {
        if (flags >= 0) {
            PENDING.set(r, (flags & 1) == 1 ? first : null);
            ISSUED.setBoolean(r, (flags & 2) != 0);
            STARTING.setBoolean(r, (flags & 4) != 0);
            STARTED.setBoolean(r, (flags & 8) != 0);
        }
        watch(first);
        watch(second);
    }

    void row(String tag, String result) {
        if (calls.size() != (first.isCompleted() ? 1 : 0) + (second.isCompleted() ? 1 : 0))
            throw new AssertionError(tag);
        out(tag, state(), result, String.join("|", calls));
    }

    static void requests() throws Exception {
        new Compare(-1).row("new", "void");
        for (int n = 0; n < 16; ++n) {
            var t = new Compare(n);
            t.row("has/" + n, "bit" + t.r.hasPending());
            t = new Compare(n);
            t.row("owner/" + n, t.ref(t.r.issuedOwner()));
            t = new Compare(n);
            t.r.writing();
            t.row("write/" + n, "void");
            for (boolean ok : VALUES) {
                t = new Compare(n);
                t.row("reply/" + n + "/" + ok, t.ref(t.r.reply(ok)));
            }
            t = new Compare(n);
            t.r.abort(t.error);
            t.row("abort/" + n, "void");
            t = new Compare(n);
            if (t.r.hasPending()) t.r.abort(t.error);
            t.row("guarded/" + n, "void");
            for (int i = 0; i < NAMES.length; ++i) {
                for (int id = 0; id < 3; ++id) {
                    t = new Compare(n);
                    var response = id == 0 ? null : id == 1 ? t.first : t.second;
                    boolean accepted = t.r.admit(new String(NAMES[i]), response);
                    t.row("admit/" + n + "/" + i + "/" + id, "bit" + accepted);
                }
            }
        }
    }

    static void incoming() throws Exception {
        for (boolean want : VALUES)
            for (boolean hasSink : VALUES)
                for (int id = 0; id < 3; ++id) {
                    final int number = id;
                    SessionExit report =
                            id == 0
                                    ? null
                                    : id == 1
                                            ? new SessionExit.Status(12)
                                            : new SessionExit.Signal("TERM", false, "done");
                    CompletableDeferred<SessionExit> sink = hasSink ? fresh() : null;
                    var t = new Compare(-1);
                    if (hasSink)
                        sink.invokeOnCompletion(
                                e -> {
                                    if (e != null || sink.getCompleted() != report)
                                        throw new AssertionError("exit payload identity");
                                    t.calls.add("sink/report" + number + "/false/" + t.state());
                                    return Unit.INSTANCE;
                                });
                    Boolean answer = ChannelRequestsKt.answerChannelRequest(want, sink, report);
                    out(
                            "exit/" + want + "/" + hasSink + "/" + id,
                            t.state(),
                            answer == null ? "null" : "boxed" + answer,
                            String.join("|", t.calls));
                }
    }

    static SessionChannel session(SshConnection c, CoroutineScope scope) {
        var lifecycle = new SshChannelStateMachine(SshChannelState.OPEN, null, () -> true);
        return new SessionChannel(
                c,
                scope,
                1,
                42,
                32768,
                0L,
                65536,
                false,
                20L,
                () -> 0L,
                kotlin.random.Random.Default,
                false,
                lifecycle);
    }

    static void guards() throws Exception {
        var transport =
                (Transport)
                        Proxy.newProxyInstance(
                                Compare.class.getClassLoader(),
                                new Class<?>[] {Transport.class},
                                (p, m, args) -> {
                                    throw new AssertionError("transport access " + m);
                                });
        var c =
                new SshConnection(
                        transport,
                        "SSH-2.0-probe",
                        (k, cont) -> false,
                        "",
                        "",
                        "",
                        "",
                        "",
                        false,
                        0L,
                        0L,
                        0L,
                        Dispatchers.getDefault(),
                        null,
                        null,
                        warn -> Unit.INSTANCE);
        var job = JobKt.Job((Job) null);
        try {
            var scope = CoroutineScopeKt.CoroutineScope(job.plus(Dispatchers.getDefault()));
            var a = session(c, scope);
            var b = session(c, scope);
            for (boolean same : VALUES)
                for (boolean active : VALUES)
                    for (boolean ready : VALUES) {
                        if (same && active != ready) continue;
                        var registered = same ? a : b;
                        CLOSE.setBoolean(a, !active);
                        CLOSE.setBoolean(registered, !ready);
                        if (a.isOpen() != active || registered.isOpen() != ready)
                            throw new AssertionError("setup");
                        var result = ChannelRequestsKt.isCurrentSession(a, registered);
                        out(
                                "guard/" + same + "/" + active + "/" + ready,
                                new Compare(-1).state(),
                                "bit" + result,
                                "");
                    }
        } finally {
            job.cancel((CancellationException) null);
        }
    }

    public static void main(String[] args) throws Exception {
        for (var klass :
                List.of(ChannelRequests.class, ChannelRequestsKt.class, SessionChannel.class)) {
            var origin = klass.getProtectionDomain().getCodeSource().getLocation().toURI();
            if (!Files.isSameFile(Path.of(origin), Path.of(args[0])))
                throw new AssertionError("Shadowed class " + klass);
        }
        try (var output = new PrintWriter(Files.newBufferedWriter(Path.of(args[1])))) {
            observations = output;
            requests();
            incoming();
            guards();
            if (output.checkError()) throw new AssertionError("Incomplete probe output");
        }
    }
}
