/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  The exitInfo deferred is independent of the request's Boolean result.
  Neither cancellation nor late status or signal packets can replace the
  first public exit observation.
-/
import Publication

namespace SSH

inductive ExitSource (e : Env) : Event → Nat → Exit → Prop
  | incoming (n : Nat) (want : Bool) (l : Link) (value : Nat)
      (found : e.byLocal n = some l) (session : l.session = true)
      (openChannel : l.sentClose = false) :
      ExitSource e (.incoming n want (some value)) l.generation (.report value)
  | cancel (ch : Nat) : ExitSource e (.cancelExit ch) ch .cancelled
  | close (ch : Nat) : ExitSource e (.localClose ch) ch .unknown
  | finish (ch : Nat) : ExitSource e (.finishExit ch) ch .unknown

def exitEvents (seen : List Observation) : List (Nat × Exit) :=
  seen.filterMap fun obs => match obs with
    | .exit ch value => some (ch, value)
    | _ => none

abbrev ExitView := Bank (Option Exit) × List (Nat × Exit)

def exitView (t : Tick) : ExitView := (t.1.exits, exitEvents t.2)

inductive ExitStep (e : Env) (ev : Event) : ExitView → Prop
  | quiet : ExitStep e ev (e.exits, [])
  | publish (ch : Nat) (value : Exit) (first : e.exits ch = none)
      (allowed : ExitSource e ev ch value) :
      ExitStep e ev (put e.exits ch (some value), [(ch, value)])

theorem resume_does_not_publish_exit (e : Env) (id : Nat) :
    exitView (e.resume id) = (e.exits, []) := by
  simp only [Env.resume, Env.finish]
  repeat' first | rfl | split

set_option maxHeartbeats 1500000

theorem peer_report (w : Abstract) (n : Nat) (want : Bool) (info : Option Nat)
    (l : Link) (value : Nat) (answer : Option Bool)
    (found : w.env.byLocal n = some l) (openChannel : ¬l.sentClose = true)
    (decided : ((w.bank l.generation).step (.incoming want l.session info)).2 =
      .respond (some value) answer) :
    ExitSource w.env (.incoming n want info) l.generation (.report value) := by
  cases s : l.session <;> simp [Spec.step, s] at decided
  rw [decided.1]
  exact .incoming _ _ _ _ found s (by simpa using openChannel)

theorem exit_boundary (w : Abstract) (ev : Event) :
    ExitStep w.env ev (exitView ((abstractStep w ev).1.env, (abstractStep w ev).2)) := by
  change ExitStep w.env ev (exitView (referenceRun w.bank (schedule w.env ev)).2)
  cases ev <;>
    simp only [schedule, Env.dispatch, Env.offer, Env.writer, Env.receipt, resume_does_not_publish_exit,
      Env.finish, Env.updateCall, Env.failWrites, Env.incoming, Env.report,
      Env.enqueue, Env.violation, Env.close, Env.reply, Env.settle, abort,
      retire, pure, bind, Script.bind, referenceRun] <;>
    repeat' first
      | exact ExitStep.quiet
      | simp only [referenceRun]
      | split
  all_goals
    refine .publish _ _ ?_ ?_
    · simp_all
    first
      | apply peer_report w <;> assumption
      | rename_i found _
        have same := List.find?_some found
        simp at same
        rw [same]
        constructor
      | rename_i found _ _
        have same := List.find?_some found
        simp at same
        rw [same]
        exact .close _

variable {e : Env} {ev : Event} {v : ExitView}

theorem ExitStep.remember (step : ExitStep e ev v) (ch : Nat) (x : Exit)
    (done : e.exits ch = some x) : v.1 ch = some x := by
  cases step with
  | quiet => exact done
  | publish n y first allowed =>
      by_cases same : ch = n
      · subst n
        rw [first] at done
        contradiction
      · simp [put, same, done]

theorem ExitStep.observed (step : ExitStep e ev v) (ch : Nat) (x : Exit)
    (found : (ch, x) ∈ v.2) :
    e.exits ch = none ∧ v.1 ch = some x ∧ ExitSource e ev ch x := by
  cases step with
  | quiet => simp at found
  | publish n y first allowed =>
      simp at found
      rcases found with ⟨rfl, rfl⟩
      exact ⟨first, by simp [put], allowed⟩

theorem exit_once (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i))
    (ch i : Nat) (x : Exit) (published : .exit ch x ∈ seen i) :
    ExitSource (actual i).env (events i) ch x ∧
      ∀ j, i < j → (actual j).env.exits ch = some x ∧ ∀ y, .exit ch y ∉ seen j := by
  have linked := infinite_refinement events actual seen start runs
  have rule (k : Nat) : ExitStep (actual k).env (events k)
      (exitView ((actual (k + 1)).env, seen k)) := by
    have ok := exit_boundary (stateAt events k) (events k)
    rw [(linked k).2] at ok
    rw [(linked k).1, (linked (k + 1)).1]
    exact ok
  have now := (rule i).observed ch x (List.mem_filterMap.mpr ⟨_, published, rfl⟩)
  refine ⟨now.2.2, ?_⟩
  intro j later
  have remembered : (actual j).env.exits ch = some x := by
    change i + 1 ≤ j at later
    induction later with
    | refl => exact now.2.1
    | @step k _ ih => exact (rule k).remember ch x ih
  refine ⟨remembered, fun y repeated => ?_⟩
  have before := ((rule j).observed ch y (List.mem_filterMap.mpr ⟨_, repeated, rfl⟩)).1
  rw [remembered] at before
  contradiction

end SSH
