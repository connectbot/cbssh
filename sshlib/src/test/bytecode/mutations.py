"""One independently exercised compiled Kotlin error per decoded operation."""

from collections import defaultdict
from pathlib import Path
import re
import sys
from zipfile import ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "python"))
from jvm_extraction import table
from kotlin_refinement import CLIENT, compile_sources


def controls(slices):
    wanted = {name for group, name, *_ in table("methods", 5) if group in slices}
    edits, witnesses = defaultdict(dict), {}
    for vector, source, before, after in table("faults", 4):
        name = vector.split()[0]
        if name not in wanted:
            continue
        if name in witnesses or before == after or before in edits[source]:
            raise ValueError(f"Duplicate or empty mutation: {name}")
        edits[source][before] = after
        witnesses[name] = vector
    if not wanted or wanted != witnesses.keys():
        raise ValueError(f"Missing controls: {wanted - witnesses.keys()}")
    contents = {}
    for source, changes in edits.items():
        original = (CLIENT.parent / source).read_text()
        for before in changes:
            if original.count(before) != 1:
                raise ValueError(f"Changed Kotlin anchor in {source}: {before}")
        # Simultaneous substitutions, including direction swaps.
        text, count = re.subn("|".join(map(re.escape, changes)), lambda m: changes[m[0]], original)
        if count != len(changes) or text == original or Path(source).name in contents:
            raise ValueError(f"Silent or overlapping mutations in {source}")
        contents[Path(source).name] = text
    return contents, witnesses


def compile_faults(slices, work, java, compiler, runtime, main_classes, library):
    sources, witnesses = controls(slices)
    compile_sources(work, java, compiler, runtime, main_classes, sources)
    # Only replace the class files that own selected methods. No compiler
    # output directory can contribute a second copy of a clean proof input.
    owners = {
        "org/connectbot/sshlib/" + owner.replace(".", "/") + ".class"
        for group, _, owner, *_ in table("methods", 5)
        if group in slices
    }
    mutant = work / "changed.jar"
    with ZipFile(library) as src, ZipFile(mutant, "w") as dest:
        for name in src.namelist():
            if name in owners:
                data = (work / "classes" / name).read_bytes()
                if data == src.read(name):
                    raise ValueError(f"Unchanged control class: {name}")
                owners.remove(name)
            else:
                data = src.read(name)
            dest.writestr(name, data)
    if owners:
        raise ValueError(f"Missing control classes: {owners}")
    return mutant, witnesses
