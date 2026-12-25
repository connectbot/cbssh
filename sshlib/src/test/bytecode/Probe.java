/*
 * Copyright 2026 Kenny Root
 * SPDX-License-Identifier: Apache-2.0
 *
 * Execute the reviewed methods on HotSpot with real Kotlin objects. Do not
 * instrument the code under test. Record fields, identity and callbacks.
 */
import java.io.*;
import java.lang.invoke.MethodType;
import java.lang.reflect.*;
import java.nio.file.*;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.stream.Collectors;
import kotlin.Unit;
import kotlin.jvm.functions.*;
import kotlinx.coroutines.*;
import org.connectbot.sshlib.SshException;
import org.connectbot.sshlib.client.*;
import org.connectbot.sshlib.client.SshChannelRegistry.Entry;
import org.connectbot.sshlib.client.sftp.*;
import org.connectbot.sshlib.crypto.*;
import org.connectbot.sshlib.protocol.*;
import org.connectbot.sshlib.transport.*;

@SuppressWarnings("unchecked")
final class Probe {
    static final ClassLoader LOADER = Probe.class.getClassLoader();
    static final String BASE = "org.connectbot.sshlib.";
    static final Map<String, Method> METHODS = new HashMap<>();
    static final SecureRandom RANDOM = new SecureRandom();
    static final Transport TRANSPORT = unused(Transport.class);
    static final CompletableJob JOB = JobKt.Job((Job) null);
    static final CoroutineScope SCOPE =
            CoroutineScopeKt.CoroutineScope(JOB.plus(Dispatchers.getDefault()));
    static final SshConnection CONNECTION =
            new SshConnection(
                    TRANSPORT,
                    "SSH-2.0-compare",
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

    static <T> T unused(Class<T> type) {
        return type.cast(
                Proxy.newProxyInstance(
                        LOADER,
                        new Class<?>[] {type},
                        (p, m, a) -> {
                            throw new AssertionError("unexpected " + m);
                        }));
    }

    static Field field(Object target, String name) throws ReflectiveOperationException {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    static Object get(Object target, String name) throws ReflectiveOperationException {
        return field(target, name).get(target);
    }

    static void set(Object target, String name, Object value) throws ReflectiveOperationException {
        field(target, name).set(target, value);
    }

    static Object construct(String program, Object... args) throws ReflectiveOperationException {
        var type = METHODS.get(program).getDeclaringClass();
        for (var constructor : type.getDeclaredConstructors()) {
            if (constructor.getParameterCount() != args.length) continue;
            constructor.setAccessible(true);
            return constructor.newInstance(args);
        }
        throw new AssertionError("Missing constructor for " + type);
    }

    static <T> CompletableDeferred<T> fresh() {
        return CompletableDeferredKt.CompletableDeferred((Job) null);
    }

    static SshChannelStateMachine lifecycle() {
        return new SshChannelStateMachine(SshChannelState.OPEN, null, () -> true);
    }

    static Entry.Established.Session established(int local, int peer) {
        return new Entry.Established.Session(
                new SessionChannel(
                        CONNECTION,
                        SCOPE,
                        local,
                        peer,
                        32768,
                        0L,
                        65536,
                        false,
                        20L,
                        () -> 0L,
                        kotlin.random.Random.Default,
                        false,
                        lifecycle()));
    }

    final Map<Object, Integer> refs = new IdentityHashMap<>();
    final List<String> events = new ArrayList<>();
    final String name;
    final long[] values;
    final Method method;
    Object target;
    String fields = "";

    Probe(String line) {
        String[] parts = line.split(" ");
        name = parts[0];
        values = Arrays.stream(parts).skip(1).mapToLong(Long::parseLong).toArray();
        method = Objects.requireNonNull(METHODS.get(name));
    }

    int n(int i) {
        return Math.toIntExact(values[i]);
    }

    boolean flag(int i) {
        return n(i) == 1;
    }

    <T> T ref(int number, T obj) {
        refs.put(obj, number);
        return obj;
    }

    String render(Object x) {
        if (x == null) return "-";
        if (x instanceof Boolean b) return b ? "1" : "0";
        if (x instanceof Number) return x.toString();
        if (x instanceof SftpPendingRequest p) return "o" + (p.ordinal() + 1);
        if (x instanceof List<?> xs)
            return xs.stream()
                    .map(y -> refs.get(y).toString())
                    .collect(Collectors.joining(",", "[", "]"));
        if (x instanceof Map<?, ?> map)
            return map.entrySet().stream()
                    .map(
                            e ->
                                    e.getKey()
                                            + "="
                                            + (e.getValue() instanceof Integer
                                                    ? e.getValue()
                                                    : refs.get(e.getValue())))
                    .collect(Collectors.joining(",", "{", "}"));
        if (!refs.containsKey(x)) throw new AssertionError("unexpected object " + x.getClass());
        return "o" + refs.get(x);
    }

    String state() {
        var row = new StringJoiner("/");
        if (!fields.isEmpty()) {
            try {
                for (String key : fields.split(" ")) row.add(render(get(target, key)));
            } catch (ReflectiveOperationException ex) {
                throw new AssertionError(ex);
            }
        }
        return row.toString();
    }

    String call(Object... args) throws Exception {
        try {
            var value = method.invoke(target, args);
            return method.getReturnType() == void.class ? "ok" : render(value);
        } catch (InvocationTargetException ex) {
            var failure = ex.getCause();
            if (failure.getClass() == SshException.class) return "ssh";
            if (failure.getClass() == IllegalStateException.class) return "state";
            if (failure.getClass() == CancellationException.class) return "cancelled";
            throw ex;
        }
    }

    String flow() throws Exception {
        if (name.equals("boundRemotePacketSize")) return call(values[0]);
        if (name.equals("releaseLocal")) {
            target = new LocalChannelWindow(n(0), 0, n(1));
            fields = "initialSize adjustmentThreshold localRemaining releasedLocal";
            set(target, "localRemaining", values[2]);
            set(target, "releasedLocal", n(3));
            return call(n(4));
        }
        if (name.equals("consumeLocal")) {
            target = new LocalChannelWindow(Integer.MAX_VALUE, 0, 1);
            fields = "localRemaining";
            set(target, fields, values[0]);
            return call(n(1));
        }
        target = new LocalChannelWindow(1, values[0], 1);
        fields = "remoteRemaining";
        return switch (name) {
            case "adjustRemote" -> call(values[1]);
            case "consumeRemote" -> call(n(1));
            default -> call(n(1), n(2));
        };
    }

    String sftp() throws Exception {
        if (name.equals("accepts")) {
            target = new SftpRequest();
            fields = "kind";
            var kinds =
                    new SftpPendingRequest[] {
                        null, SftpPendingRequest.OPEN, SftpPendingRequest.READ
                    };
            set(target, fields, kinds[n(0)]);
            return call(kinds[n(1)]);
        }
        if (name.equals("getId")) {
            target = construct(name);
            fields = "serial";
        } else {
            target = new SftpDispatcher(unused(SftpPacketTransport.class), new SftpStateMachine());
            fields = "allocatedRequests";
        }
        set(target, fields, values[0]);
        return call();
    }

    String global() throws Exception {
        target = new GlobalRequestStateMachine();
        var queue = (List<CompletableDeferred<byte[]>>) get(target, "pending");
        if (name.equals("getHasCapacity")) {
            fields = "pending";
            for (int i = 0; i < n(0); i++) queue.add(ref(i, fresh()));
            return call();
        }
        if (name.equals("getHasReply")) {
            fields = "received";
            set(target, fields, n(0));
            return call();
        }
        set(target, "selected", n(0));
        if (name.equals("receiveReply")) {
            fields = "selected received";
            set(target, "received", n(1));
            return call();
        }
        for (int i = 1; i <= 3; i++) queue.add(ref(i, fresh()));
        if (name.equals("writing")) {
            fields = "pending selected";
            return call(n(1) == 4 ? ref(4, fresh()) : queue.get(n(1) - 1));
        }
        fields = "pending selected received";
        set(target, "received", n(1));
        for (var p : queue)
            p.invokeOnCompletion(
                    failure -> {
                        if (failure != null) throw new AssertionError(failure);
                        events.add(
                                "complete/"
                                        + render(p)
                                        + "/"
                                        + render(p.getCompleted())
                                        + "@"
                                        + state());
                        return Unit.INSTANCE;
                    });
        return call(flag(2) ? ref(5, new byte[] {1}) : null);
    }

    static PacketWriter writer(PacketIO io) {
        return new PacketWriter(
                SCOPE,
                Dispatchers.getDefault(),
                io,
                (error, k) -> {
                    throw new AssertionError(error);
                },
                64);
    }

    String writer() throws Exception {
        if (Modifier.isStatic(method.getModifiers())) {
            Object[] args = Arrays.stream(values).mapToObj(Math::toIntExact).toArray();
            return call(args);
        }
        if (name.equals("checkCaller") || name.equals("selectable")) {
            var job =
                    n(0) < 0
                            ? null
                            : (Job)
                                    Proxy.newProxyInstance(
                                            LOADER,
                                            new Class<?>[] {Job.class},
                                            (p, m, a) ->
                                                    switch (m.getName()) {
                                                        case "isActive" -> {
                                                            events.add("active");
                                                            yield flag(0);
                                                        }
                                                        case "getCancellationException" ->
                                                                new CancellationException();
                                                        default -> throw new AssertionError(m);
                                                    });
            Function0<Boolean> ready =
                    () -> {
                        events.add("ready");
                        return flag(1);
                    };
            Function1<Object, Object> effect =
                    k -> {
                        throw new AssertionError("caller effect");
                    };
            target = construct(name, job, ready, effect);
            return call();
        }
        target = writer(new PacketIO(TRANSPORT, RANDOM, false));
        fields = "keyExchanges";
        set(target, fields, n(0));
        return call();
    }

    String registry() throws Exception {
        target = new SshChannelRegistry();
        if (name.equals("ownsChannel")) {
            var e = established(10, 20);
            return call(e, flag(0) ? e.getChannel() : established(10, 20).getChannel());
        }
        fields = "disconnected entriesByLocalRecipient localRecipientByRemoteRecipient";
        var owners = (Map<Integer, Entry>) get(target, "entriesByLocalRecipient");
        var peers = (Map<Integer, Integer>) get(target, "localRecipientByRemoteRecipient");
        if (name.equals("detachLocked")) {
            set(target, "disconnected", n(0) < 0);
            for (int i = 0; i < n(0); i++) {
                owners.put(10 + i, ref(1 + i, established(10 + i, 20 + i)));
                peers.put(20 + i, 10 + i);
            }
            return call();
        }
        boolean removing = name.equals("removeLocked");
        int i = removing ? 0 : 1;
        boolean promote = name.equals("promoteLocked");
        set(target, "disconnected", !removing && flag(0));
        Integer bound = flag(i + 1) ? 20 : null;
        Entry.Pending pending =
                promote && !flag(4)
                        ? new Entry.Pending.Forwarding(10, fresh(), 32768, 1024, lifecycle(), bound)
                        : new Entry.Pending.Session(
                                10, fresh(), lifecycle(), bound, (m, k) -> Unit.INSTANCE);
        ref(1, pending);
        if (n(i) == 1) owners.put(10, pending);
        if (n(i) == 2) owners.put(10, ref(2, established(10, 20)));
        int remote = promote ? n(2) : n(i + 2);
        if (remote != 0) peers.put(20, remote == 1 ? 10 : 11);
        if (promote)
            return call(pending, ref(3, established(flag(3) ? 10 : 11, flag(5) ? 20 : 21)));
        if (!name.equals("bindLocked")) return call(pending);
        var result = call(pending, 20);
        if (!Objects.equals(bound, pending.getRemoteChannelNumber()))
            events.add("bound/" + render(pending.getRemoteChannelNumber()));
        return result;
    }

    <T> T provider(Class<T> type, int id, boolean present) {
        if (!present) return null;
        return ref(
                id,
                type.cast(
                        Proxy.newProxyInstance(
                                LOADER,
                                new Class<?>[] {type},
                                (p, m, args) -> {
                                    if (!m.getName().equals("destroy")) throw new AssertionError(m);
                                    events.add("destroy/o" + id);
                                    return null;
                                })));
    }

    void observedInstall(PacketIO io) throws Exception {
        for (String side : List.of("send", "receive")) {
            Object aead = get(io, side + "Aead");
            if (aead != null) events.add(side + "/" + render(aead));
            Object cipher = get(io, side + "Cipher");
            if (cipher != null)
                events.add(
                        side
                                + "/"
                                + render(cipher)
                                + "/"
                                + render(get(io, side + "Mac"))
                                + "/"
                                + render(get(io, side + "Etm")));
            Object compressor = get(io, side + "Compressor");
            Object active = get(io, side + "CompressionActive");
            if (compressor != null || Boolean.TRUE.equals(active))
                events.add(side + "Compression/" + render(compressor) + "/" + render(active));
        }
    }

    String keys() throws Exception {
        var io = new PacketIO(TRANSPORT, RANDOM, false);
        if (name.startsWith("install")) {
            Object pending =
                    construct(
                            "aead_destroy",
                            provider(PacketAead.class, 1, true),
                            provider(PacketAead.class, 2, true));
            var compressor = provider(PacketCompressor.class, 7, flag(0));
            var writer = writer(io);
            set(writer, "keyExchanges", 2);
            set(io, "sendSequenceNumber", 13L);
            set(io, "receiveSequenceNumber", 14L);
            var result =
                    name.equals("installOutboundKeys")
                            ? call(io, pending, compressor, flag(1), flag(2), writer)
                            : call(io, pending, compressor, flag(1), flag(2));
            observedInstall(io);
            for (String side : List.of("send", "receive")) {
                long seq = (Long) get(io, side + "SequenceNumber");
                if (seq == 0) events.add(side + "Reset");
                else if (seq != (side.equals("send") ? 13 : 14))
                    throw new AssertionError("unexpected counter");
            }
            int depth = (Integer) get(writer, "keyExchanges");
            if (depth == 1) events.add("release");
            else if (depth != 2) throw new AssertionError("unexpected depth");
            return result;
        }
        if (name.startsWith("aead_") || name.startsWith("pair_")) {
            boolean destroy = name.endsWith("_destroy");
            if (name.startsWith("aead_")) {
                fields = "outbound inbound";
                target =
                        construct(
                                name,
                                provider(PacketAead.class, 1, flag(0)),
                                provider(PacketAead.class, 2, flag(1)));
            } else {
                fields =
                        "outboundCipher outboundMac outboundEtm inboundCipher inboundMac inboundEtm";
                boolean recv = name.equals("pair_installInbound"), mode = !destroy && flag(2);
                target =
                        construct(
                                name,
                                provider(PacketCipher.class, 1, recv || flag(0)),
                                provider(PacketMac.class, 2, recv || flag(1)),
                                mode,
                                provider(
                                        PacketCipher.class,
                                        3,
                                        destroy ? flag(2) : !recv || flag(0)),
                                provider(PacketMac.class, 4, destroy ? flag(3) : !recv || flag(1)),
                                mode);
            }
            if (destroy) return call();
            var result = call(io);
            observedInstall(io);
            return result;
        }
        target = io;
        if (name.startsWith("reset")) {
            fields = "sendSequenceNumber receiveSequenceNumber";
            set(io, "sendSequenceNumber", values[0]);
            set(io, "receiveSequenceNumber", values[0]);
            return call();
        }
        fields =
                "sendAead sendCipher sendMac sendEtm receiveAead receiveCipher receiveMac receiveEtm";
        int id = 1;
        for (String side : List.of("send", "receive")) {
            set(io, side + "Aead", provider(PacketAead.class, id++, flag(0)));
            set(io, side + "Cipher", provider(PacketCipher.class, id++, flag(1)));
            set(io, side + "Mac", provider(PacketMac.class, id++, flag(2)));
            set(io, side + "Etm", true);
        }
        if (name.endsWith("Aead")) return call(provider(PacketAead.class, 7, true));
        return call(
                provider(PacketCipher.class, 7, true), provider(PacketMac.class, 8, true), flag(3));
    }

    String run(String slice) throws Exception {
        var exit =
                switch (slice) {
                    case "Flow" -> flow();
                    case "Sftp" -> sftp();
                    case "Writer" -> writer();
                    case "Keys" -> keys();
                    case "Global" -> global();
                    case "Registry" -> registry();
                    default -> throw new AssertionError(slice);
                };
        return exit + "\t" + state() + "\t" + String.join(",", events);
    }

    public static void main(String[] args) throws Exception {
        var slices = new HashMap<String, String>();
        for (String row : Files.readAllLines(Path.of(args[1]))) {
            if (row.startsWith("#")) continue;
            var cols = row.split("\t");
            var klass = Class.forName(BASE + cols[2]);
            var origin = klass.getProtectionDomain().getCodeSource().getLocation().toURI();
            if (!Files.isSameFile(Path.of(origin), Path.of(args[0])))
                throw new AssertionError("Shadowed " + klass);
            for (Method m : klass.getDeclaredMethods()) {
                String descriptor =
                        MethodType.methodType(m.getReturnType(), m.getParameterTypes())
                                .descriptorString();
                if (!(m.getName() + descriptor).equals(cols[3])) continue;
                m.setAccessible(true);
                if (METHODS.put(cols[1], m) != null) throw new AssertionError(cols[1]);
                slices.put(cols[1], cols[0]);
            }
        }
        // The test drivers never submit a write or read. No background action
        // can change the seeded state while a synchronous kernel is running.
        JOB.cancel((CancellationException) null);
        try (var out = Files.newBufferedWriter(Path.of(args[3]))) {
            for (String line : Files.readAllLines(Path.of(args[2]))) {
                var probe = new Probe(line);
                out.write(line + "\t" + probe.run(slices.get(probe.name)));
                out.newLine();
            }
        }
    }
}
