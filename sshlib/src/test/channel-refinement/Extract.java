/*
 * Copyright 2026 Kenny Root
 * SPDX-License-Identifier: Apache-2.0
 *
 * Convert the two production class files to lists of instructions. Branches
 * count instructions to skip, starting *after* the branch. No interpretation
 * of conditions, reachability or application logic happens here.
 */
import java.lang.classfile.*;
import java.lang.classfile.instruction.*;
import java.lang.reflect.AccessFlag;
import java.nio.file.Path;
import java.util.*;

final class Extract {
    final String owner;

    Extract(String packageName) {
        owner = "org/connectbot/sshlib/client/" + packageName + "ChannelRequests";
    }

    static final String PROMISE = "Lkotlinx/coroutines/CompletableDeferred;";
    static final String EXIT = "Lorg/connectbot/sshlib/SessionExit;";
    static final String CHANNEL = "Lorg/connectbot/sshlib/client/SessionChannel;";
    static final Map<String, String> FIELDS =
            Map.of("pending", PROMISE, "started", "Z", "starting", "Z", "issued", "Z");
    static final Map<String, String> METHODS =
            Map.of(
                    "<init>()V",
                    "init",
                    "hasPending()Z",
                    "inspect",
                    "issuedOwner()" + PROMISE,
                    "issuedOwner",
                    "admit(Ljava/lang/String;" + PROMISE + ")Z",
                    "admit",
                    "writing()V",
                    "writing",
                    "reply(Z)" + PROMISE,
                    "reply",
                    "abort(Ljava/lang/Throwable;)V",
                    "abort");
    static final Map<String, String> STATIC =
            Map.of(
                    "isCurrentSession(" + CHANNEL + CHANNEL + ")Z", "current",
                    "answerChannelRequest(Z" + PROMISE + EXIT + ")Ljava/lang/Boolean;", "incoming");
    static final Map<String, String> CALLS =
            Map.of(
                    "INVOKESPECIAL java/lang/Object.<init>()V", "superInit",
                    "INVOKESTATIC kotlin/jvm/internal/Intrinsics.checkNotNullParameter(Ljava/lang/Object;Ljava/lang/String;)V",
                            "check",
                    "INVOKESTATIC kotlin/jvm/internal/Intrinsics.areEqual(Ljava/lang/Object;Ljava/lang/Object;)Z",
                            "equal",
                    "INVOKESTATIC java/lang/Boolean.valueOf(Z)Ljava/lang/Boolean;", "box",
                    "INVOKEVIRTUAL org/connectbot/sshlib/client/SessionChannel.isOpen()Z", "isOpen",
                    "INVOKEINTERFACE kotlinx/coroutines/CompletableDeferred.complete(Ljava/lang/Object;)Z",
                            "complete",
                    "INVOKEINTERFACE kotlinx/coroutines/CompletableDeferred.completeExceptionally(Ljava/lang/Throwable;)Z",
                            "fail");

    static void require(boolean ok, Object context) {
        if (!ok) throw new IllegalArgumentException("Unsupported request bytecode: " + context);
    }

    String encode(Instruction i, Map<Label, Integer> labels, int pc) {
        String op = i.opcode().name().toLowerCase(Locale.ROOT);
        return switch (i) {
            case LoadInstruction l -> {
                require(
                        l.slot() < 4
                                && (l.typeKind() == TypeKind.INT
                                        || l.typeKind() == TypeKind.REFERENCE),
                        l);
                yield ".load " + l.slot();
            }
            case StoreInstruction s -> {
                require(
                        s.slot() < 4
                                && (s.typeKind() == TypeKind.INT
                                        || s.typeKind() == TypeKind.REFERENCE),
                        s);
                yield ".store " + s.slot();
            }
            case FieldInstruction f -> {
                var name = f.name().stringValue();
                require(
                        (i.opcode() == Opcode.GETFIELD || i.opcode() == Opcode.PUTFIELD)
                                && owner.equals(f.owner().asInternalName())
                                && f.type().stringValue().equals(FIELDS.get(name)),
                        f);
                yield "." + op + " ." + name;
            }
            case InvokeInstruction call -> {
                String method =
                        i.opcode()
                                + " "
                                + call.owner().asInternalName()
                                + "."
                                + call.name().stringValue()
                                + call.type().stringValue();
                require(CALLS.containsKey(method), method);
                yield "." + CALLS.get(method);
            }
            case BranchInstruction b -> {
                int skip = labels.get(b.target()) - pc - 1;
                require(
                        skip >= 0
                                && Set.of(
                                                "goto",
                                                "ifeq",
                                                "ifne",
                                                "ifnull",
                                                "ifnonnull",
                                                "if_acmpeq",
                                                "if_acmpne")
                                        .contains(op),
                        b);
                yield "." + op + " " + skip;
            }
            case ConstantInstruction c ->
                    switch (i.opcode()) {
                        case ICONST_0 -> ".push (.bit false)";
                        case ICONST_1 -> ".push (.bit true)";
                        case ACONST_NULL -> ".push .nil";
                        case LDC, LDC_W ->
                                switch ((String) c.constantValue()) {
                                    case "exec", "shell", "subsystem" ->
                                            ".push (.text ." + c.constantValue() + ")";
                                    case "type", "cause", "caller", "registered" -> ".push .label";
                                    default ->
                                            throw new IllegalArgumentException(
                                                    "Unsupported literal " + c);
                                };
                        default -> throw new IllegalArgumentException("Unsupported constant " + c);
                    };
            default ->
                    switch (i.opcode()) {
                        case DUP, POP, IRETURN, ARETURN -> "." + op;
                        case RETURN -> ".voidReturn";
                        default ->
                                throw new IllegalArgumentException("Unsupported instruction " + i);
                    };
        };
    }

    String body(CodeModel code) {
        require(code.exceptionHandlers().isEmpty(), code);
        var labels = new HashMap<Label, Integer>();
        var ops = new ArrayList<Instruction>();
        for (var elem : code) {
            if (elem instanceof LabelTarget t) labels.put(t.label(), ops.size());
            if (elem instanceof Instruction i) ops.add(i);
        }
        var result = new StringJoiner(",\n    ", "[\n    ", "]");
        for (int pc = 0; pc < ops.size(); pc++) result.add(encode(ops.get(pc), labels, pc));
        return result.toString();
    }

    void read(Path root, boolean fileFacade, Map<String, String> program) throws Exception {
        String name = fileFacade ? owner + "Kt" : owner;
        var cf = ClassFile.of();
        var clazz = cf.parse(root.resolve(name + ".class"));
        var problems = cf.verify(clazz);
        require(problems.isEmpty(), problems);
        require(
                name.equals(clazz.thisClass().asInternalName())
                        && clazz.flags().has(AccessFlag.FINAL)
                        && clazz.interfaces().isEmpty()
                        && clazz.superclass()
                                .orElseThrow()
                                .asInternalName()
                                .equals("java/lang/Object"),
                name);
        var fields = new HashMap<>(fileFacade ? Map.<String, String>of() : FIELDS);
        for (var field : clazz.fields()) {
            require(
                    field.flags().flags().equals(Set.of(AccessFlag.PRIVATE))
                            && field.fieldType()
                                    .stringValue()
                                    .equals(fields.remove(field.fieldName().stringValue())),
                    field);
        }
        require(fields.isEmpty(), fields);
        var methods = new HashMap<>(fileFacade ? STATIC : METHODS);
        for (var method : clazz.methods()) {
            String key = method.methodName().stringValue() + method.methodType().stringValue();
            String target = methods.remove(key);
            require(
                    target != null
                            && method.flags().has(AccessFlag.STATIC) == fileFacade
                            && method.flags().has(AccessFlag.PUBLIC)
                            && !method.flags().has(AccessFlag.SYNCHRONIZED),
                    key);
            program.put(target, body(method.code().orElseThrow()));
        }
        require(methods.isEmpty(), methods);
    }

    public static void main(String[] args) throws Exception {
        var program = new TreeMap<String, String>();
        var extractor =
                new Extract(args.length == 1 ? "" : "control" + Integer.parseInt(args[1]) + "/");
        extractor.read(Path.of(args[0]), false, program);
        extractor.read(Path.of(args[0]), true, program);
        program.forEach((key, value) -> System.out.println("  " + key + " := " + value));
    }
}
