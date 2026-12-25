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
    "requests": {
        "lifo": ("CanStep", "Success"),
        "deny-success": ("StateMatches", "Success"),
        "accept-failure": ("StateMatches", "Failure"),
    },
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
    writer = replace(writer, "eligible(keyExchanges, it.type)",
                     'fault("gate-bypass") || eligible(keyExchanges, it.type)')
    writer += '\ninternal fun fault(name: String) = System.getProperty("ssh.fault") == name\n'
    connection = (CLIENT / "SshConnection.kt").read_text()
    globals_source = (CLIENT / "GlobalRequestStateMachine.kt").read_text()
    globals_source = replace(globals_source, "val request = pending.removeFirst()",
                             'val request = if (fault("lifo")) pending.removeLast() else pending.removeFirst()')
    globals_source = replace(globals_source, "request.complete(result)", """request.complete(when {
            fault("deny-success") -> null
            fault("accept-failure") -> result ?: byteArrayOf()
            else -> result
        })""")
    globals_source = replace(globals_source, "    private fun completeHead(",
                             "    fun drop(request: CompletableDeferred<ByteArray?>) { pending.remove(request) }\n"
                             "    private fun completeHead(")
    cancel = "if (VERIFY_TRANSITIONS) (protocolTrace as? GlobalObserver)?.cancelled(deferred)"
    connection = replace(connection, cancel, 'if (fault("drop-cancelled")) globalRequests.drop(deferred)\n'
                         '            ' + cancel)

    return compile_sources(work, java, compiler, runtime, main_classes, {
        "PacketWriter.kt": writer, "SshConnection.kt": connection, "GlobalRequestStateMachine.kt": globals_source,
    })


def compile_sources(work, java, compiler, runtime, main_classes, contents):
    """Shadow only selected library classes on an isolated verifier classpath."""
    work.mkdir(parents=True, exist_ok=True)
    classes = work / "classes"
    if classes.exists():
        shutil.rmtree(classes)
    sources = []
    for filename, source in contents.items():
        path = work / filename
        path.write_text(source)
        sources.append(path)
    # Preserve the module name used for internal Kotlin method mangling.
    metadata, = (Path(main_classes) / "META-INF").glob("*.kotlin_module")
    library = runtime.split(os.pathsep)[0]
    if not library.endswith(".jar") or str(main_classes) in runtime.split(os.pathsep):
        raise ValueError("Compile controls against the packaged library")
    subprocess.run([java, "-cp", compiler, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-jvm-target", "17", "-no-stdlib", "-no-reflect", "-classpath", runtime,
                    "-Xfriend-paths=" + library, "-module-name", metadata.stem,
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
