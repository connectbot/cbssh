/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  The receipt and decision are independent. Neither may disappear while
  the caller is off the dispatcher, including during connection teardown.
-/
import Causality

namespace SSH

def Retained (old new : Calls) (obs : List Observation) : Prop :=
  ∀ id q, old id = some q → ∃ r, new id = some r ∧
    (q.written = true → r.written = true) ∧
    (r.decision = q.decision ∨ ∃ out, .settled id out ∈ obs)

theorem kept (calls : Calls) (obs : List Observation) : Retained calls calls obs :=
  fun _ q h => ⟨q, h, fun w => w, .inl rfl⟩

theorem retained_change (old : Calls) (i : Nat) (v : Option Invocation) (obs : List Observation)
    (here : ∀ q, old i = some q → ∃ r, v = some r ∧
      (q.written = true → r.written = true) ∧
      (r.decision = q.decision ∨ ∃ out, .settled i out ∈ obs)) :
    Retained old (put old i v) obs := by
  intro id q present
  by_cases eq : id = i
  · subst id
    simpa [put] using here q present
  · exact ⟨q, by simp [put, eq, present], fun h => h, .inl rfl⟩

theorem retains_phase (old : Calls) (i : Nat) (f : Invocation → Phase) (obs : List Observation) :
    Retained old (put old i ((old i).map (fun q => { q with phase := f q }))) obs := by
  apply retained_change
  intro q h
  rw [h, Option.map_some]
  exact ⟨_, rfl, fun w => w, .inl rfl⟩

theorem retains_settlement (old mid : Calls) (i : Nat) (out : Outcome)
    (before : Retained old mid [.settled i out]) :
    Retained old (put mid i ((mid i).map fun q => { q with decision := some out })) [.settled i out] := by
  intro id q present
  obtain ⟨r, found, written, answer⟩ := before id q present
  by_cases same : id = i
  · subst i
    exact ⟨{ r with decision := some out }, by simp [put, found], written, .inr ⟨out, by simp⟩⟩
  · exact ⟨r, by simp [put, same, found], written, answer⟩

set_option maxHeartbeats 1500000

theorem retention_step (w : Abstract) (ev : Event) :
    Retained w.env.calls (abstractStep w ev).1.env.calls (abstractStep w ev).2 := by
  let action := (referenceRun w.bank (schedule w.env ev)).2
  change Retained _ action.1.calls action.2
  unfold action
  cases ev <;>
    simp only [schedule, Env.dispatch, Env.offer, Env.writer, Env.receipt, resume_calls,
      Env.finish, Env.updateCall, Env.failWrites, Env.incoming, Env.report,
      Env.enqueue, Env.violation, Env.close, Env.reply, Env.settle, abort,
      retire, pure, bind, Script.bind, referenceRun] <;>
    repeat' first
      | exact kept _ _
      | simp only [referenceRun]
      | split
      | apply retains_phase
      | apply retains_settlement
  all_goals
    apply retained_change
    intro q h
    simp_all
  all_goals split <;> simp_all

end SSH
