/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  The owner checks caller activity once. Cancellation before this point
  prevents a write in every interleaving. A later cancellation has no
  authority to undo an already selected operation.
-/
import Replies

namespace SSH

def phases (calls : Calls) (i : Nat) := (calls i).map Invocation.phase

def permittedPhase (e : Env) (i : Nat) (after : Option Phase) : Prop :=
  ∀ p, phases e.calls i = some p →
    after = some p ∨ (p = .submitted ∧ e.results i = none) ∨
    (p = .selected ∧ ∃ next, after = some next ∧ next ≠ .submitted)

def phaseChange (e : Env) (next : Bank (Option Phase)) :=
  ∀ id, permittedPhase e id (next id)

theorem same_phase (e : Env) : phaseChange e (phases e.calls) :=
  fun _ _ h => Or.inl h

theorem only_phase (e : Env) (i : Nat) (q : Option Invocation)
    (rule : permittedPhase e i (q.map Invocation.phase)) :
    phaseChange e (phases (put e.calls i q)) := by
  intro id
  by_cases eq : id = i
  · subst id
    simpa [phases, put] using rule
  · simpa [phases, put, eq] using same_phase e id

theorem decide_same_phase (old : Calls) (i : Nat) (out : Outcome) :
    phases (put old i ((old i).map fun q => { q with decision := some out })) = phases old := by
  funext j
  by_cases eq : j = i
  · subst j
    cases h : old i <;> simp [phases, put, h]
  · simp [phases, put, eq]

set_option maxHeartbeats 1600000

theorem phases_step (w : Abstract) (ev : Event) :
    phaseChange w.env (phases (abstractStep w ev).1.env.calls) := by
  change phaseChange _ (phases (referenceRun w.bank (schedule w.env ev)).2.1.calls)
  cases ev <;>
    simp only [schedule, Env.dispatch, Env.offer, Env.writer, Env.receipt, resume_calls,
      Env.finish, Env.updateCall, Env.failWrites, Env.incoming, Env.report,
      Env.enqueue, Env.violation, Env.close, Env.reply, Env.settle, abort,
      retire, pure, bind, Script.bind, referenceRun] <;>
    repeat' first
      | exact same_phase _
      | simp only [referenceRun, decide_same_phase]
      | split
  all_goals
    apply only_phase
    simp_all [permittedPhase, phases]
  all_goals
    intro p q _ ph
    cases p <;> simp [ph]

theorem no_earlier_selection (events : Nat → Event) (id j i : Nat) (before : j ≤ i)
    (now : phases (stateAt events i).env.calls id ≠ some .selected ∧
      ∀ p, phases (stateAt events i).env.calls id = some p → p = .submitted) :
    phases (stateAt events j).env.calls id ≠ some .selected := by
  induction before with
  | refl => exact now.1
  | @step i _ ih =>
      have old (p : Phase) (h : phases (stateAt events i).env.calls id = some p) :
          p = .submitted := by
        rcases phases_step (stateAt events i) (events i) id p h with same | start | ⟨_, q, hq, ne⟩
        · exact now.2 _ same
        · exact start.1
        · exact False.elim (ne (now.2 q hq))
      apply ih
      exact ⟨(fun h => by cases old .selected h), old⟩

theorem result_kept (e : Env) (ev : Event) (v : Projection)
    (out : permits e ev v) (id : Nat) (done : e.results id ≠ none) : v.1 id ≠ none := by
  rcases v with ⟨next, _ | ⟨⟨i, x⟩, _ | ⟨_, _⟩⟩⟩
  · change next = e.results at out
    rw [out]
    exact done
  · change e.results i = none ∧ next = put e.results i (some x) ∧ _ at out
    by_cases same : i = id
    · exact False.elim (done (same ▸ out.1))
    · simp [out.2.1, put, Ne.symm same, done]
  · exact False.elim out

theorem stays_submitted (events : Nat → Event) (id i j : Nat) (later : i ≤ j)
    (submitted : phases (stateAt events i).env.calls id = some .submitted)
    (done : (stateAt events i).env.results id ≠ none) :
    phases (stateAt events j).env.calls id = some .submitted ∧
      (stateAt events j).env.results id ≠ none := by
  induction later with
  | refl => exact ⟨submitted, done⟩
  | @step k _ ih =>
      refine ⟨?_, result_kept _ _ _ (published (stateAt events k) (events k)) id ih.2⟩
      rcases phases_step (stateAt events k) (events k) id .submitted ih.1 with same | start | changed
      · exact same
      · exact False.elim (ih.2 start.2)
      · cases changed.1

theorem WireStep.after_selection {w : Abstract} {ev : Event} {v : Port}
    (step : WireStep w ev v) (ch peer id : Nat) (r : Request)
    (queued : .queued (.request ch peer id r) ∈ v.2.2) : phases w.env.calls id = some .selected := by
  cases step <;> simp [appendPacket] at queued
  case request i q l call _ selected _ _ _ =>
    rcases queued with ⟨rfl, rfl, rfl, rfl⟩
    simp [phases, call, selected]

theorem cancelled_before_selection (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i))
    (i id : Nat) (cancel : events i = .cancel id)
    (waiting : phases (actual i).env.calls id = some .submitted) :
    ∀ j ch peer r, .writing (.request ch peer id r) ∉ seen j := by
  have linked := infinite_refinement events actual seen start runs
  have trace : WireTrace events seen := by
    intro j
    have step := wire_boundary (stateAt events j) (events j)
    rw [(linked j).2] at step
    exact step
  rw [(linked i).1] at waiting
  change phases (stateAt events i).env.calls id = _ at waiting
  have done : (stateAt events (i + 1)).env.results id ≠ none := by
    obtain ⟨q, called, _⟩ := Option.map_eq_some_iff.mp waiting
    cases last : (stateAt events i).env.results id <;>
      simp [stateAt, abstractStep, cancel, schedule, Env.finish, referenceRun, called, last, put]
  intro j ch peer r sent
  have queued := (trace j).fromQueue (.request ch peer id r) (List.mem_filter.mpr ⟨sent, rfl⟩)
  obtain ⟨k, _, earlier⟩ := queued_before events seen trace _ j queued
  have selected := (trace k).after_selection ch peer id r (List.mem_filter.mpr ⟨earlier, rfl⟩)
  rcases Nat.lt_or_ge i k with before | after
  · have still : phases (stateAt events (i + 1)).env.calls id = some .submitted := by
      rw [stateAt, cancel]
      simp only [abstractStep, schedule, referenceRun, Env.finish]
      split <;> exact waiting
    rw [(stays_submitted events id (i + 1) k before still done).1] at selected
    contradiction
  · exact no_earlier_selection events id k i after (by simp [waiting]) selected

end SSH
