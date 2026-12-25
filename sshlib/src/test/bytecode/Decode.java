/*
 * Copyright 2026 Kenny Root
 * SPDX-License-Identifier: Apache-2.0
 *
 * Structural decoder only. The meaning of the instructions is in Bytecode.lean.
 */
import java.lang.classfile.*;
import java.lang.classfile.instruction.*;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.reflect.AccessFlag;
import java.nio.file.*;
import java.util.*;
import java.util.jar.JarFile;

final class Decode {
    static final String BASE = "org/connectbot/sshlib/";
    final Map<String, String> calls = new TreeMap<>();
    final Set<String> fields = new TreeSet<>();
    final Set<String> usedCalls = new TreeSet<>();
    final Set<String> usedFields = new TreeSet<>();

    static void require(boolean ok, Object context) {
        if (!ok) throw new IllegalArgumentException("Unsupported JVM input: " + context);
    }

    static List<String[]> manifest(Path root, String name, int width) throws Exception {
        var rows = new ArrayList<String[]>();
        for (String row : Files.readAllLines(root.resolve(name + ".tsv"))) {
            if (row.startsWith("#")) continue;
            String[] cols = row.split("\t", -1);
            require(cols.length == width && Arrays.stream(cols).noneMatch(String::isBlank), row);
            rows.add(cols);
        }
        require(!rows.isEmpty(), name);
        return rows;
    }

    Decode(Path root) throws Exception {
        for (var row : manifest(root, "calls", 2))
            require(calls.put(row[0], row[1]) == null, row[0]);
        for (var row : manifest(root, "fields", 2))
            require(fields.add(BASE + row[0].replace('.', '/') + "." + row[1]), row[0]);
    }

    static String slot(int index, TypeKind type) {
        require(
                index >= 0
                        && index < 8
                        && Set.of(TypeKind.REFERENCE, TypeKind.INT, TypeKind.LONG).contains(type),
                index);
        return " " + index;
    }

    String encode(String owner, Instruction i, Map<Label, Integer> labels, int pc, int length) {
        String op = i.opcode().name().toLowerCase(Locale.ROOT);
        return switch (i) {
            case LoadInstruction l -> ".load" + slot(l.slot(), l.typeKind());
            case StoreInstruction s -> ".store" + slot(s.slot(), s.typeKind());
            case FieldInstruction f -> {
                var name = f.name().stringValue();
                String id = f.owner().asInternalName() + "." + name + ":" + f.type().stringValue();
                require(
                        (i.opcode() == Opcode.GETFIELD || i.opcode() == Opcode.PUTFIELD)
                                && owner.equals(f.owner().asInternalName())
                                && fields.contains(id),
                        id);
                usedFields.add(id);
                yield (i.opcode() == Opcode.GETFIELD ? ".get ." : ".put .") + name;
            }
            case InvokeInstruction call -> {
                String id =
                        i.opcode()
                                + " "
                                + call.owner().asInternalName()
                                + "."
                                + call.name().stringValue()
                                + call.type().stringValue();
                String target = calls.get(id);
                require(target != null, id);
                usedCalls.add(id);
                if (target.startsWith("call ")) {
                    require(
                            i.opcode() != Opcode.INVOKESTATIC
                                    && call.typeSymbol()
                                            .returnType()
                                            .descriptorString()
                                            .equals("V"),
                            id);
                    target += " " + (1 + call.typeSymbol().parameterCount());
                }
                yield "." + target;
            }
            case InvokeDynamicInstruction d -> {
                var b = d.bootstrapMethod();
                require(
                        b.kind() == DirectMethodHandleDesc.Kind.STATIC
                                && b.owner()
                                        .descriptorString()
                                        .equals("Ljava/lang/invoke/StringConcatFactory;")
                                && b.methodName().equals("makeConcatWithConstants")
                                && b.lookupDescriptor()
                                        .equals(
                                                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;"
                                                        + "Ljava/lang/invoke/MethodType;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;")
                                && d.name().equalsString("makeConcatWithConstants")
                                && d.type().stringValue().matches("[(][IJ]+[)]Ljava/lang/String;")
                                && d.bootstrapArgs().size() == 1
                                && d.bootstrapArgs().getFirst() instanceof String recipe
                                && recipe.chars().filter(c -> c == 1).count()
                                        == d.typeSymbol().parameterCount(),
                        d);
                yield ".concat " + d.typeSymbol().parameterCount();
            }
            case NewObjectInstruction n ->
                    switch (n.className().asInternalName()) {
                        case BASE + "SshException" -> ".push (.fresh .ssh)";
                        case "java/lang/IllegalStateException" -> ".push (.fresh .state)";
                        default ->
                                throw new IllegalArgumentException("Unsupported allocation " + i);
                    };
            case TypeCheckInstruction t -> {
                require(
                        i.opcode() == Opcode.CHECKCAST
                                && Set.of(
                                                "java/util/Map",
                                                "java/lang/Integer",
                                                "java/lang/Number",
                                                "java/lang/Boolean",
                                                "java/lang/Iterable",
                                                "kotlinx/coroutines/CompletableDeferred")
                                        .contains(t.type().asInternalName()),
                        t);
                yield ".cast ."
                        + switch (t.type().asInternalName()) {
                            case "java/util/Map" -> "map";
                            case "java/lang/Integer", "java/lang/Number" -> "number";
                            case "java/lang/Boolean" -> "boolean";
                            case "java/lang/Iterable" -> "iterable";
                            default -> "deferred";
                        };
            }
            case BranchInstruction b -> {
                int target = labels.get(b.target());
                require(target > pc && target < length, b);
                String branch =
                        switch (i.opcode()) {
                            case GOTO -> ".goto";
                            case IFNULL -> ".ifNull true";
                            case IFNONNULL -> ".ifNull false";
                            case IF_ACMPEQ -> ".same true";
                            case IF_ACMPNE -> ".same false";
                            case IFEQ, IFNE, IFLT, IFGT, IFGE, IFLE -> ".zero ." + op.substring(2);
                            case IF_ICMPEQ, IF_ICMPNE, IF_ICMPLT, IF_ICMPGT, IF_ICMPGE, IF_ICMPLE ->
                                    ".cmp ." + op.substring(7);
                            default -> throw new IllegalArgumentException("Unsupported jump " + i);
                        };
                yield branch + " " + (target - pc - 1);
            }
            case ConstantInstruction c -> {
                if (i.opcode() == Opcode.ACONST_NULL) yield ".push .nil";
                yield switch (c.constantValue()) {
                    case String s -> ".push .string";
                    case Integer n -> ".push (.i (" + n + "))";
                    case Long n -> ".push (.l (" + n + "))";
                    default -> throw new IllegalArgumentException("Unsupported constant " + c);
                };
            }
            default ->
                    switch (i.opcode()) {
                        case DUP,
                                POP,
                                NOP,
                                IRETURN,
                                LRETURN,
                                ARETURN,
                                IADD,
                                ISUB,
                                LADD,
                                LSUB,
                                I2L,
                                L2I,
                                LCMP,
                                ATHROW ->
                                "." + op;
                        case RETURN -> ".returnVoid";
                        default ->
                                throw new IllegalArgumentException("Unsupported instruction " + i);
                    };
        };
    }

    String decode(String owner, MethodModel method, String kind) {
        var flags = method.flags();
        require(
                Set.of("method", "locked", "static").contains(kind)
                        && flags.has(AccessFlag.STATIC) == kind.equals("static")
                        && flags.has(AccessFlag.SYNCHRONIZED) == kind.equals("locked"),
                method);
        var code = method.code().orElseThrow();
        require(code.exceptionHandlers().isEmpty(), method);
        var labels = new HashMap<Label, Integer>();
        var ops = new ArrayList<Instruction>();
        for (var element : code) {
            if (element instanceof LabelTarget label) labels.put(label.label(), ops.size());
            if (element instanceof Instruction insn) ops.add(insn);
        }
        require(!ops.isEmpty(), method);
        var encoded = new StringJoiner(", ", "[", "]");
        for (int pc = 0; pc < ops.size(); pc++)
            encoded.add(encode(owner, ops.get(pc), labels, pc, ops.size()));
        return encoded.toString();
    }

    // Follow the source-level caller through synthetic private-access bridges
    // and the sealed protection interface. Record every invocation, including
    // repeated calls from one method. This is a structural check, not a proof
    // that a coroutine or a callback is reached.
    static void link(Map<String, String[]> methods, List<String> links, String key, String caller) {
        String normalized = key.replace(".access$", ".");
        if (key.startsWith(BASE + "client/PendingProtection.")) {
            for (var family : List.of("PendingAeadProtection", "PendingCipherProtection")) {
                var candidate = key.replace("/PendingProtection.", "/" + family + ".");
                if (methods.containsKey(candidate))
                    links.add(methods.get(candidate)[1] + "\tinterface\t" + caller);
            }
        } else if (methods.containsKey(key)) {
            links.add(methods.get(key)[1] + "\tdirect\t" + caller);
        } else if (methods.containsKey(normalized)) {
            links.add(methods.get(normalized)[1] + "\tbridge\t" + caller);
        } else if (key.contains(".access$")) {
            // Instance bridges have the receiver as an extra first parameter.
            int dot = key.indexOf('.');
            String receiver = "(L" + key.substring(0, dot) + ";";
            normalized = normalized.replace(receiver, "(");
            if (methods.containsKey(normalized))
                links.add(methods.get(normalized)[1] + "\tbridge\t" + caller);
        }
    }

    static String signature(MethodModel m) {
        return m.methodName().stringValue() + m.methodType().stringValue();
    }

    public static void main(String[] args) throws Exception {
        var root = Path.of(args[0]);
        var decoder = new Decode(root);
        var cf = ClassFile.of();
        var methods = new LinkedHashMap<String, String[]>();
        var owners = new TreeSet<String>();
        for (var row : manifest(root, "methods", 5)) {
            String owner = BASE + row[2].replace('.', '/');
            require(
                    row[1].matches("[a-z][a-zA-Z0-9_]*")
                            && methods.put(owner + "." + row[3], row) == null,
                    row[1]);
            owners.add(owner);
        }
        var seen = new TreeMap<String, String>();
        var links = new ArrayList<String>();
        var declarations = new TreeSet<String>();
        try (var jar = new JarFile(args[1])) {
            for (var entry : jar.stream().toList()) {
                if (!entry.getName().endsWith(".class")) continue;
                var clazz = cf.parse(jar.getInputStream(entry).readAllBytes());
                var owner = clazz.thisClass().asInternalName();
                require(entry.getName().equals(owner + ".class"), entry);
                boolean target = owners.remove(owner);
                if (target) {
                    var problems = cf.verify(clazz);
                    require(problems.isEmpty(), problems);
                    require(clazz.majorVersion() == 61, owner);
                    for (var field : clazz.fields()) {
                        String key =
                                owner
                                        + "."
                                        + field.fieldName().stringValue()
                                        + ":"
                                        + field.fieldType().stringValue();
                        if (decoder.fields.contains(key)) {
                            require(
                                    declarations.add(key)
                                            && !field.flags().has(AccessFlag.STATIC)
                                            && field.flags().has(AccessFlag.PRIVATE),
                                    key);
                            if (field.fieldName().equalsString("remoteRemaining"))
                                require(field.flags().has(AccessFlag.VOLATILE), key);
                        }
                    }
                }
                for (var method : clazz.methods()) {
                    String id = owner + "." + signature(method);
                    if (methods.containsKey(id)) {
                        var row = methods.get(id);
                        require(
                                clazz.flags().has(AccessFlag.FINAL)
                                        || method.flags().has(AccessFlag.FINAL)
                                        || method.flags().has(AccessFlag.STATIC)
                                        || method.flags().has(AccessFlag.PRIVATE),
                                id);
                        require(
                                seen.put(row[1], decoder.decode(owner, method, row[4])) == null,
                                id);
                    }
                    if (method.code().isEmpty()) continue;
                    for (var element : method.code().get()) {
                        if (element instanceof InvokeInstruction c) {
                            var key =
                                    c.owner().asInternalName()
                                            + "."
                                            + c.name().stringValue()
                                            + c.type().stringValue();
                            link(methods, links, key, id.substring(BASE.length()));
                        } else if (element instanceof InvokeDynamicInstruction d) {
                            for (var arg : d.bootstrapArgs()) {
                                if (arg instanceof DirectMethodHandleDesc mh) {
                                    var type = mh.owner().descriptorString();
                                    var key =
                                            type.substring(1, type.length() - 1)
                                                    + "."
                                                    + mh.methodName()
                                                    + mh.lookupDescriptor();
                                    link(methods, links, key, id.substring(BASE.length()));
                                }
                            }
                        }
                    }
                }
            }
        }
        require(owners.isEmpty() && seen.size() == methods.size(), owners);
        require(declarations.equals(decoder.fields), "missing field declaration");
        if (args.length == 3) {
            require(
                    decoder.usedFields.equals(decoder.fields)
                            && decoder.usedCalls.equals(decoder.calls.keySet()),
                    "stale bindings");
            for (var name : seen.keySet())
                require(
                        links.stream()
                                .anyMatch(
                                        line ->
                                                line.startsWith(name + "\tbridge\t")
                                                        || line.startsWith(name + "\tinterface\t")
                                                        || line.startsWith(name + "\tdirect\t")
                                                                && !line.contains(".access$")),
                        "orphan " + name);
        }
        Collections.sort(links);
        Files.write(Path.of(args[2]), links);
        seen.forEach((name, ops) -> System.out.println("def " + name + " : List Op := " + ops));
    }
}
