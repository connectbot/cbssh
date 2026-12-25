"""Deliberately wrong Kotlin implementations, each with a distinguishing input.

A control counts only if the very same bytecode interpreter returns a normal
result and Lean proves that result differs from the independent contract.
Unsupported opcodes, compiler errors and proof timeouts all fail the job.
"""

from dataclasses import dataclass
from pathlib import Path
import subprocess


@dataclass(frozen=True)
class Control:
    name: str
    pre: str
    command: str
    edits: tuple[tuple[str, str], ...]


@dataclass(frozen=True)
class GuardControl:
    name: str
    arguments: str
    edits: tuple[tuple[str, str], ...]


@dataclass(frozen=True)
class OwnerControl:
    name: str
    pre: str
    edits: tuple[tuple[str, str], ...]


@dataclass(frozen=True)
class InspectControl:
    name: str
    edits: tuple[tuple[str, str], ...]


IDLE = "{}"
STARTED = "⟨.free, some 7⟩"
QUEUED = "⟨.reserved ⟨7, .exec⟩, none⟩"
SENT = "⟨.owed ⟨7, .exec⟩, none⟩"
CONTROLS = (
    InspectControl("always_pending",
                   (("fun hasPending(): Boolean = pending != null", "fun hasPending(): Boolean = true"),)),
    OwnerControl("held_before_write", QUEUED, (("if (issued) pending else null", "pending"),)),
    OwnerControl("lost_owner", SENT, (("if (issued) pending else null", "null"),)),
    GuardControl("reuse_session", "false false true",
                 (("registered === caller && registered.isOpen", "registered.isOpen"),)),
    GuardControl("ignore_closed", "true false false",
                 (("registered === caller && registered.isOpen", "registered === caller"),)),
    Control("overwrite", SENT, ".offer .other (some 9)",
            (("if (pending != null) return false", ""),)),
    Control("silent_steals", SENT, ".offer .other none",
            (("if (reply != null) {", "if (reply == null) pending = null\n        if (reply != null) {"),)),
    Control("repeat_start", STARTED, ".offer .shell (some 8)",
            (("(started || reply == null)", "reply == null"),)),
    Control("miss_subsystem", STARTED, ".offer .subsystem (some 8)",
            ((' || type == "subsystem"', ""),)),
    Control("forgot_write", QUEUED, ".write",
            (("issued = true", "issued = false"),)),
    Control("early_reply", QUEUED, ".reply true",
            (("if (!issued) return null", ""),)),
    Control("flip_reply", SENT, ".reply false",
            (("owner.complete(success)", "owner.complete(!success)"),)),
    Control("complete_first", SENT, ".reply true",
            (("owner.complete(success)", ""),
             ("val owner = pending ?: return null", "val owner = pending ?: return null\n        owner.complete(success)"))),
    Control("consume_refusal", SENT, ".reply false",
            (("if (starting && success)", "if (starting)"),)),
    Control("drop_abort", SENT, ".abort 3",
            (("owner?.completeExceptionally(cause)", ""),)),
    Control("ignore_queued_close", QUEUED, ".abort 3 true",
            (("fun hasPending(): Boolean = pending != null", "fun hasPending(): Boolean = issued"),)),
    Control("close_as_refusal", QUEUED, ".abort 3",
            (("owner?.completeExceptionally(cause)", "owner?.complete(false)"),)),
    Control("unsolicited", IDLE, ".incoming false true none",
            (("return if (wantReply) handled else null", "return handled"),)),
    Control("lost_exit", SENT, ".incoming false true (some 17)",
            (("if (handled) exit.complete(report)", ""),)),
    Control("wrong_channel_type", IDLE, ".incoming true false (some 17)",
            (("return if (wantReply) handled else null", "return if (wantReply) report != null else null"),)),
)


def compile_controls(work: Path, java, compiler, runtime, source):
    """Compile in private packages so the production binary cannot be shadowed."""
    sources = []
    package = "package org.connectbot.sshlib.client"
    for index, control in enumerate(CONTROLS):
        target = work / f"control{index}" / "ChannelRequests.kt"
        target.parent.mkdir()
        text = source
        header = f"{package}.control{index}\n\nimport org.connectbot.sshlib.client.SessionChannel"
        for before, after in ((package, header), *control.edits):
            if text.count(before) != 1:
                raise ValueError(f"Stale mutation anchor for {control.name}: {before}")
            text = text.replace(before, after)
        target.write_text(text)
        sources.append(target)
    classes = work / "controls"
    subprocess.run([java, "-cp", compiler, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-jvm-target", "17", "-no-stdlib", "-no-reflect", "-classpath", runtime,
                    "-d", classes, *sources], check=True, timeout=150)
    return classes


def control_proofs(extract, classes):
    yield """import Refinement

namespace SSH
open Jvm
set_option maxRecDepth 8192
set_option maxHeartbeats 4000000

def detected (p : Programs) (s : Spec) (action : Command) : Prop :=
  ∃ r, execute p s.image action = some r ∧ r ≠ expected (s.step action)

def inspectDetected (p : Programs) : Prop :=
  ∃ r, invoke p.inspect {} [.self] = some r ∧ r ≠ ⟨{}, some (.bit false), []⟩

def ownerDetected (p : Programs) (s : Spec) : Prop :=
  ∃ r, invoke p.issuedOwner s.image [.self] = some r ∧
    r ≠ ⟨s.image, some (reference .promise s.issuedOwner), []⟩

def guardDetected (p : Programs) (same active ready : Bool) : Prop :=
  ∃ r, currentSession p same active ready = some r ∧
    r ≠ ⟨{}, some (.bit (same && ready)), []⟩
"""
    for index, control in enumerate(CONTROLS):
        if isinstance(control, InspectControl):
            obligation = f"inspectDetected bad_{control.name}"
        elif isinstance(control, OwnerControl):
            obligation = f"ownerDetected bad_{control.name} {control.pre}"
        elif isinstance(control, GuardControl):
            obligation = f"guardDetected bad_{control.name} {control.arguments}"
        else:
            obligation = f"detected bad_{control.name} {control.pre} ({control.command})"
        yield f"""
def bad_{control.name} : Programs where
{extract(classes, str(index))}
theorem detects_{control.name} : {obligation} := by
  refine ⟨_, rfl, ?_⟩
  intro h
  first
    | have value := congrArg Result.value h
      cases value
      done
    | cases h
"""
    yield "end SSH\n"
