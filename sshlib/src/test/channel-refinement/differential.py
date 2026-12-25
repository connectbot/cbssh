"""Differentially execute production method bodies, independent of Spec.step."""

from itertools import product
import os
from pathlib import Path
import shutil
import subprocess

from adapters import packaged_runtime

SOURCE = Path(__file__).resolve().parent / "probe"
BITS = ("false", "true")


def inputs():
    yield "new"
    for mask in range(16):
        yield f"has/{mask}"
        yield f"owner/{mask}"
        yield f"write/{mask}"
        for value in BITS:
            yield f"reply/{mask}/{value}"
        yield f"abort/{mask}"
        yield f"guarded/{mask}"
        for name, promise in product(range(10), range(3)):
            yield f"admit/{mask}/{name}/{promise}"
    for want, sink, report in product(BITS, BITS, range(3)):
        yield f"exit/{want}/{sink}/{report}"
    for same, active, ready in product(BITS, repeat=3):
        if same == "false" or active == ready:
            yield f"guard/{same}/{active}/{ready}"


def observations(text):
    rows = [row.split("\t") for row in text.splitlines()]
    if len(rows) != 611 or any(len(row) != 4 for row in rows) or [row[0] for row in rows] != list(inputs()):
        raise ValueError("Missing, reordered or malformed JVM probe input")
    if sum(bool(r[3]) for r in rows) != 28 or "BAD:" in text:
        raise ValueError("Missing callback or invalid word in JVM probe")
    return rows


def compare(model, runtime, corrupted=False):
    expected = observations(runtime)
    if corrupted:
        # A false isOpen contract changes exactly the two alias cases.
        for row in expected:
            if row[0].startswith("guard/true/"):
                row[2] = {"bittrue": "bitfalse", "bitfalse": "bittrue"}[row[2]]
    for actual, wanted in zip(observations(model), expected, strict=True):
        if actual != wanted:
            raise ValueError(f"Interpreter disagreement: {actual} vs {wanted}")
    return len(expected)


def check_probe(work, build, run_lean, java, runtime, main_classes, library):
    production = packaged_runtime(runtime, main_classes, library)
    subprocess.run(
        [
            Path(java).with_name("javac"),
            "-proc:none",
            "-encoding",
            "UTF-8",
            "--release",
            "17",
            "-cp",
            production,
            "-d",
            work,
            SOURCE / "Compare.java",
        ],
        check=True,
        timeout=60,
    )
    output = work / "jvm.tsv"
    subprocess.run(
        [java, "-ea", "-cp", production + os.pathsep + str(work), "Compare", library, output],
        check=True,
        timeout=60,
    )
    concrete = output.read_text()
    shutil.copyfile(SOURCE / "Probe.lean", work / "Probe.lean")
    modeled = run_lean("--run", "Probe.lean", stdout=subprocess.PIPE).stdout
    (build / "interpreter.tsv").write_text(modeled)
    (build / "jvm.tsv").write_text(concrete)
    count = compare(modeled, concrete)

    # Import a distinct copy so that no checked .olean can be overwritten.
    source = (work / "Jvm.lean").read_text()
    anchor = ".isOpen, .channel _ b :: stack => some ({ s with stack := .bit b :: stack }, 0)"
    if source.count(anchor) != 1:
        raise ValueError("Changed isOpen interpreter contract")
    (work / "WrongJvm.lean").write_text(source.replace(anchor, anchor.replace(".bit b", ".bit (!b)")))
    (work / "WrongCompiled.lean").write_text(
        (work / "Compiled.lean").read_text().replace("import Jvm", "import WrongJvm")
    )
    (work / "WrongProbe.lean").write_text(
        (work / "Probe.lean").read_text().replace("import Compiled", "import WrongCompiled")
    )
    for module in ("WrongJvm", "WrongCompiled"):
        run_lean("-o", module + ".olean", module + ".lean")
    corrupted = run_lean("--run", "WrongProbe.lean", stdout=subprocess.PIPE).stdout
    compare(corrupted, concrete, corrupted=True)
    (build / "wrong-interpreter.tsv").write_text(corrupted)
    return count
