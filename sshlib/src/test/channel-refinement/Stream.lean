/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  A single order on all channel requests and responses. Compare entire
  prefixes to preserve multiplicity even when packet contents are equal.
-/
import Observable
import Wire

namespace SSH

def admissionAt (out : List Observation) : Option Packet :=
  match (wire out).head? with
  | some (.queued p) => some p
  | _ => none

theorem granted {out : List Observation} {p : Packet} (h : admissionAt out = some p) :
    .queued p ∈ wire out := by
  unfold admissionAt at h
  split at h
  · cases h
    exact List.mem_of_mem_head? (by assumption)
  · contradiction

theorem WireStep.single_grant {w : Abstract} {ev : Event} {v : Port}
    (step : WireStep w ev v) (p : Packet) (h : .queued p ∈ v.2.2) :
    v.2.2 = [.queued p] := by
  cases step <;> simp_all [appendPacket]

theorem grant_of_queued {w : Abstract} {ev : Event} {e : Env} {seen : List Observation}
    (step : WireStep w ev (port (e, seen))) {p : Packet} (obs : .queued p ∈ seen) :
    admissionAt seen = some p := by
  have only : wire seen = [.queued p] :=
    step.single_grant p (List.mem_filter.mpr ⟨obs, rfl⟩)
  simp [admissionAt, only]

abbrev Flow := Option Nat × List Packet × Option Packet × List Visible

def flow (t : Tick) : Flow :=
  (t.1.writerFailure, t.1.queue, admissionAt t.2, traffic (visible t.2))

inductive Movement (e : Env) : Flow → Prop
  | idle : Movement e (e.writerFailure, e.queue, none, [])
  | append (p : Packet) (ready : e.writerFailure = none) :
      Movement e (none, e.queue ++ [p], some p, [])
  | emit (p : Packet) (rest : List Packet) (ready : e.writerFailure = none)
      (head : e.queue = p :: rest) :
      Movement e (none, rest, none, [onWire p])
  | stop (cause : Nat) : Movement e (some cause, [], none, [])

theorem resume_flow (e : Env) (i : Nat) : flow (e.resume i) = flow (e, []) := by
  simp only [Env.resume, Env.finish]
  repeat' first | rfl | split

theorem packet_traffic (p : Packet) :
    traffic (visible [.writing p]) = [onWire p] := by cases p <;> rfl

set_option maxHeartbeats 1200000

theorem flow_boundary (w : Abstract) (ev : Event) :
    Movement w.env (flow ((abstractStep w ev).1.env, (abstractStep w ev).2)) := by
  change Movement w.env (flow (referenceRun w.bank (schedule w.env ev)).2)
  cases ev <;>
    simp only [schedule, Env.dispatch, Env.offer, Env.writer, Env.receipt, resume_flow,
      Env.finish, Env.updateCall, Env.failWrites, Env.incoming, Env.report,
      Env.enqueue, Env.violation, Env.close, Env.reply, Env.settle, abort,
      retire, pure, bind, Script.bind, referenceRun] <;>
    repeat' first
      | exact Movement.idle
      | exact Movement.stop _
      | simp only [referenceRun]
      | split
  all_goals
    have ready : w.env.writerFailure = none := by simp_all
    simp only [flow, ready, packet_traffic]
    first
      | exact Movement.append _ ready
      | exact Movement.emit _ _ ready (by assumption)

def balanced (failure : Option Nat) (queue : List Packet) (prior sent : List Visible) : Prop :=
  ∃ rest, prior = sent ++ rest ∧ (failure = none → rest = queue.map onWire)

theorem Movement.advance {e : Env} {f : Flow} (m : Movement e f)
    (prior sent : List Visible) (ok : balanced e.writerFailure e.queue prior sent) :
    balanced f.1 f.2.1 (prior ++ f.2.2.1.toList.map onWire) (sent ++ f.2.2.2) := by
  obtain ⟨rest, rfl, known⟩ := ok
  cases m with
  | idle => exact ⟨rest, by simp, known⟩
  | stop => exact ⟨rest, by simp⟩
  | append p ready =>
      rw [known ready]
      exact ⟨e.queue.map onWire ++ [onWire p], by simp⟩
  | emit p tail ready head =>
      rw [known ready, head]
      exact ⟨tail.map onWire, by simp⟩

theorem fifo_prefix (events : Nat → Event) (seen : Nat → List Observation)
    (outputs : ∀ i, (abstractStep (stateAt events i) (events i)).2 = seen i)
    (n : Nat) : balanced (stateAt events n).env.writerFailure (stateAt events n).env.queue
      (through (fun i => (admissionAt (seen i)).toList.map onWire) n)
      (through (fun i => traffic (visible (seen i))) n) := by
  induction n with
  | zero => exact ⟨[], rfl, fun _ => rfl⟩
  | succ i ih =>
      have move := flow_boundary (stateAt events i) (events i)
      rw [outputs i] at move
      exact move.advance _ _ ih

end SSH
