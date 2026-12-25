"""Compile a closed DAG of Lean files in a fresh search path."""

from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait
from graphlib import TopologicalSorter
import os
import re
import shutil
import subprocess


def lean_runner(work):
    lean = shutil.which(os.environ.get("LEAN", "lean"))
    if not lean:
        raise ValueError("Set LEAN to the Lean 4.22.0 executable")
    version = subprocess.check_output([lean, "--short-version"], text=True).strip()
    if version != "4.22.0":
        raise ValueError(f"Expected Lean 4.22.0, got {version}")

    def run(*args, **kwargs):
        return subprocess.run(
            [lean, "--trust=0", "-DwarningAsError=true", "-j", "2", *args],
            env={**os.environ, "LEAN_PATH": str(work.resolve())},
            cwd=work,
            check=True,
            text=True,
            timeout=180,
            **kwargs,
        )

    return run, version


def check_modules(work, run_lean, modules):
    """Check two independent branches at a time. Only import checked artifacts."""
    graph = TopologicalSorter()
    for module in modules:
        source = (work / (module + ".lean")).read_text()
        dependencies = set(re.findall(r"^import\s+(.+)$", source, re.MULTILINE))
        if not dependencies.issubset(modules):
            raise ValueError(f"Unexpected import in {module}: {dependencies - set(modules)}")
        graph.add(module, *sorted(dependencies))
    graph.prepare()
    with ThreadPoolExecutor(max_workers=2) as workers:
        pending = {}
        while graph.is_active():
            for module in graph.get_ready():
                print(f"Checking {module}.lean", flush=True)
                task = workers.submit(run_lean, "-o", module + ".olean", module + ".lean")
                pending[task] = module
            done, _ = wait(pending, return_when=FIRST_COMPLETED)
            for task in done:
                task.result()
                graph.done(pending.pop(task))
