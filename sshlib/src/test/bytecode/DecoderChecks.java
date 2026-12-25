/*
 * Copyright 2026 Kenny Root
 * SPDX-License-Identifier: Apache-2.0
 */
import java.lang.classfile.*;
import java.nio.file.Path;
import java.util.*;

// Deliberately outside the production JAR. Compile on the same JDK as Decode.
final class DecoderChecks {
    static int accepted(int n) {
        return n < 0 ? 0 : n;
    }

    static int unsupported(int n) {
        return n * 2;
    }

    static long unknownCall(long n) {
        return Math.abs(n);
    }

    static int externalField;

    static int unknownField() {
        return externalField;
    }

    static boolean backward(boolean b) {
        while (b) b = false;
        return b;
    }

    static int handler(int x) {
        try {
            return x;
        } catch (Throwable t) {
            return 0;
        }
    }

    static float unsupportedType(float x) {
        return x;
    }

    static synchronized void lockMismatch() {}

    public static void main(String[] args) throws Exception {
        var cf = ClassFile.of();
        var clazz =
                cf.parse(
                        DecoderChecks.class
                                .getResourceAsStream("/DecoderChecks.class")
                                .readAllBytes());
        var decoder = new Decode(Path.of(args[0]));
        var expected =
                new HashSet<>(
                        List.of(
                                "unsupported",
                                "unknownCall",
                                "unknownField",
                                "backward",
                                "handler",
                                "unsupportedType",
                                "lockMismatch"));
        boolean accepted = false;
        for (var method : clazz.methods()) {
            String name = method.methodName().stringValue();
            if (name.equals("accepted")) {
                decoder.decode("DecoderChecks", method, "static");
                accepted = true;
            } else if (expected.remove(name)) {
                try {
                    decoder.decode("DecoderChecks", method, "static");
                    throw new AssertionError("Accepted unsupported method: " + name);
                } catch (IllegalArgumentException correct) {
                    // A compiler error, malformed class or missing method must not count.
                }
            }
        }
        if (!accepted || !expected.isEmpty())
            throw new AssertionError("Missing fixtures: " + expected);
    }
}
