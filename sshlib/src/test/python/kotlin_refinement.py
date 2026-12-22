"""Build private verification classes, then run each fault in a fresh JVM."""
import os
import shutil
import subprocess
from pathlib import Path

CLIENT = Path("src/main/kotlin/org/connectbot/sshlib/client")
MAIN = "org.connectbot.sshlib.client.RefinementRecording"
# One compiled copy contains all alternatives. Each JVM enables at most one.
FAULTS = {
    "batch": {
        "permit-leak": ("StateMatches", "Receipt"),
        "early-completion": ("StateMatches", "Select"),
        "gate-bypass": ("CanStep", "Select"),
    },
    "blocked": {},
    "requests": {"lifo": ("CanStep", "Reply")},
    "disconnect": {"drop-cancelled": ("StateMatches", "Cancel")},
}


def replace(source, before, after, count=1):
    if source.count(before) != count:
        raise ValueError(f"Stale Kotlin mutation: {before}")
    return source.replace(before, after)


def compile_probes(work, java, compiler, runtime, main_classes):
    writer = (CLIENT / "PacketWriter.kt").read_text()
    writer = replace(writer, "const val VERIFY_TRANSITIONS = false", "const val VERIFY_TRANSITIONS = true")
    writer = replace(writer, "completed.permits.release()",
                     'if (!fault("permit-leak")) completed.permits.release()')
    writer = replace(writer, 'if (VERIFY_TRANSITIONS) (trace as? WriterObserver)?.transition("Select")',
                     'if (fault("early-completion")) next.completion.complete(Unit)\n'
                     '                    if (VERIFY_TRANSITIONS) (trace as? WriterObserver)?.transition("Select")')
    writer = replace(writer, "keyExchanges == 0 || allowedDuringKex(it.type)",
                     'fault("gate-bypass") || keyExchanges == 0 || allowedDuringKex(it.type)')
    writer += '\ninternal fun fault(name: String) = System.getProperty("ssh.fault") == name\n'
    connection = (CLIENT / "SshConnection.kt").read_text()
    connection = replace(connection, "pendingGlobalRequests.removeFirstOrNull()?.also",
                         '(if (fault("lifo")) pendingGlobalRequests.removeLastOrNull() '
                         'else pendingGlobalRequests.removeFirstOrNull())?.also', 2)
    cancel = "if (VERIFY_TRANSITIONS) (protocolTrace as? GlobalObserver)?.cancelled(deferred)"
    connection = replace(connection, cancel, 'if (fault("drop-cancelled")) pendingGlobalRequests.remove(deferred)\n'
                         '            ' + cancel)

    work.mkdir(parents=True, exist_ok=True)
    classes = work / "classes"
    if classes.exists():
        shutil.rmtree(classes)
    sources = [work / "PacketWriter.kt", work / "SshConnection.kt"]
    for path, contents in zip(sources, (writer, connection)):
        path.write_text(contents)
    # Preserve the module name used for internal Kotlin method mangling.
    metadata, = (Path(main_classes) / "META-INF").glob("*.kotlin_module")
    subprocess.run([java, "-cp", compiler, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-jvm-target", "17", "-no-stdlib", "-no-reflect", "-classpath", runtime,
                    "-Xfriend-paths=" + main_classes, "-module-name", metadata.stem,
                    "-d", classes, *sources], check=True, timeout=240)
    return str(classes.resolve()) + os.pathsep + runtime


def recordings(work, java, compiler, runtime, main_classes):
    classpath = compile_probes(work, java, compiler, runtime, main_classes)
    for scenario, faults in FAULTS.items():
        for fault, expected in [("", None), *faults.items()]:
            name = scenario + ("-" + fault if fault else "")
            output = work / (name + ".steps")
            output.unlink(missing_ok=True)
            subprocess.run([java, "-cp", classpath, "-Dssh.fault=" + fault, MAIN, scenario, output],
                           check=True, timeout=90)
            yield name, scenario, output.read_text(), expected
