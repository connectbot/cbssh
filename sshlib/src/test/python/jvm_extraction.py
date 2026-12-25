"""Extract reviewed instructions and packaged call sites for both Lean checkers."""

import os
from pathlib import Path
import re
import subprocess

SOURCE = Path(__file__).resolve().parent.parent / "bytecode"


def table(name, columns):
    rows = []
    for line in (SOURCE / f"{name}.tsv").read_text().splitlines():
        if line.startswith("#"):
            continue
        row = line.split("\t")
        if len(row) != columns or not all(row):
            raise ValueError(f"Malformed {name} row: {line}")
        rows.append(row)
    if not rows:
        raise ValueError(f"Empty {name} inventory")
    return rows


def decode(java, work, runtime, jar, module):
    links = work / (module + ".tsv")
    cmd = [java, "-cp", str(work) + os.pathsep + runtime, "Decode", SOURCE, jar, links]
    if module == "Faulty":
        cmd.append("controls")
    bodies = subprocess.check_output(cmd, text=True, timeout=90)
    programs = {}
    for line in bodies.splitlines():
        match = re.fullmatch(r"def (\w+) : List Op := (\[.+])", line)
        if not match or match[1] in programs:
            raise ValueError(f"Invalid decoded method: {line}")
        programs[match[1]] = match[2]
    required = {row[1] for row in table("methods", 5)}
    if programs.keys() != required:
        raise ValueError("Incorrect set of decoded methods")
    if module == "Compiled":
        expected = ["\t".join(row) for row in table("callers", 3)]
        if links.read_text().splitlines() != expected:
            raise ValueError("Changed packaged call sites. Review the caller, then update callers.tsv")
    text = f"import Bytecode\nnamespace VM.{module}\n{bodies}end VM.{module}\n"
    (work / f"{module}.lean").write_text(text)
    return programs
