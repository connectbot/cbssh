/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Derive witnesses in the observed trace. A flag in the scheduler's state
  alone is insufficient evidence that the corresponding event occurred.
-/
import Publication

namespace SSH

abbrev Calls := Bank (Option Invocation)

def evidence (id : Nat) : Option Invocation → List Observation
  | none => []
  | some q =>
      [.invoked id q.channel q.request] ++
      (if q.written then [.receipt id] else []) ++
      q.decision.toList.map (.settled id ·)

def origin (q : Invocation) := (q.channel, q.request)

def supported (old new : Calls) (seen : List Observation) : Prop :=
  ∀ id, (∀ k, (old id).map origin = some k → (new id).map origin = some k) ∧
    ∀ obs, obs ∈ evidence id (new id) → obs ∈ evidence id (old id) ∨ obs ∈ seen

theorem unchanged (old : Calls) (seen : List Observation) : supported old old seen :=
  fun _ => ⟨fun _ h => h, fun _ h => Or.inl h⟩

theorem modified (old : Calls) (i : Nat) (v : Option Invocation) (seen : List Observation)
    (keep : ∀ k, (old i).map origin = some k → v.map origin = some k)
    (here : ∀ obs, obs ∈ evidence i v → obs ∈ evidence i (old i) ∨ obs ∈ seen) :
    supported old (put old i v) seen := by
  intro id
  by_cases eq : id = i
  · subst id
    simp only [put, ↓reduceIte]
    exact ⟨keep, here⟩
  · simp only [put, eq, ↓reduceIte]
    exact unchanged old seen id

theorem new_call (old : Calls) (i ch : Nat) (req : Request) (p : Phase)
    (fresh : old i = none) :
    supported old (put old i (some { channel := ch, request := req, phase := p }))
      [.invoked i ch req] := by
  apply modified
  · simp [fresh]
  simp [evidence]

theorem write_completed (old : Calls) (i : Nat) :
    supported old (put old i ((old i).map (fun q => { q with written := true })))
      [.receipt i] := by
  apply modified
  · cases old i <;> exact fun _ h => h
  cases old i <;> simp [evidence]

theorem phase_changed (old : Calls) (i : Nat) (p : Invocation → Phase)
    (seen : List Observation) :
    supported old (put old i ((old i).map (fun q => { q with phase := p q }))) seen := by
  apply modified
  · cases old i <;> exact fun _ h => h
  cases old i <;> exact fun _ h => Or.inl h

theorem settled (old mid : Calls) (i : Nat) (out : Outcome)
    (before : supported old mid [.settled i out]) :
    supported old (put mid i ((mid i).map (fun q => { q with decision := some out })))
      [.settled i out] := by
  have step : supported mid (put mid i ((mid i).map (fun q => { q with decision := some out })))
      [.settled i out] := by
    apply modified
    · cases mid i <;> exact fun _ h => h
    cases mid i <;> simp [evidence]
    exact fun _ h => h.elim (fun prev => Or.inl (Or.inr (Or.inl prev))) Or.inr
  intro id
  exact ⟨fun k h => (step id).1 k ((before id).1 k h),
    fun obs h => ((step id).2 obs h).elim ((before id).2 obs) Or.inr⟩

theorem resume_calls (e : Env) (id : Nat) :
    (e.resume id).1.calls = e.calls := by
  simp only [Env.resume, Env.finish]
  repeat' first | rfl | split

set_option maxHeartbeats 1500000

theorem supported_step (w : Abstract) (ev : Event) :
    supported w.env.calls (abstractStep w ev).1.env.calls (abstractStep w ev).2 := by
  let action := (referenceRun w.bank (schedule w.env ev)).2
  change supported _ action.1.calls action.2
  unfold action
  cases ev <;>
    simp only [schedule, Env.dispatch, Env.offer, Env.writer, Env.receipt, resume_calls,
      Env.finish, Env.updateCall, Env.failWrites, Env.incoming, Env.report,
      Env.enqueue, Env.violation, Env.close, Env.reply, Env.settle, abort,
      retire, pure, bind, Script.bind, referenceRun] <;>
    repeat' first
      | exact unchanged _ _
      | simp only [referenceRun]
      | split
      | apply new_call <;> simp_all
      | apply write_completed
      | apply phase_changed
      | apply settled
  all_goals
    apply modified
    all_goals
      cases w.env.calls _ <;> simp only [Option.map]
      all_goals repeat' first | exact fun _ h => h | exact fun _ h => Or.inl h | split

theorem stable_call (events : Nat → Event) (id atSubmit later : Nat) (k : Nat × Request)
    (before : atSubmit ≤ later)
    (initialCall : ((stateAt events atSubmit).env.calls id).map origin = some k) :
    ((stateAt events later).env.calls id).map origin = some k := by
  induction before with
  | refl => exact initialCall
  | @step j _ ih =>
      exact (supported_step (stateAt events j) (events j) id).1 k ih

def Previously (seen : Nat → List Observation) (i : Nat) (obs : Observation) : Prop :=
  ∃ j, j < i ∧ obs ∈ seen j

theorem evidence_origin (events : Nat → Event) (seen : Nat → List Observation)
    (outputs : ∀ i, (abstractStep (stateAt events i) (events i)).2 = seen i)
    (id : Nat) (obs : Observation) (i : Nat)
    (h : obs ∈ evidence id ((stateAt events i).env.calls id)) : Previously seen i obs := by
  induction i with
  | zero => exact False.elim (List.not_mem_nil h)
  | succ i ih =>
      rcases (supported_step (stateAt events i) (events i) id).2 obs h with prev | now
      · obtain ⟨j, earlier, found⟩ := ih prev
        exact ⟨j, Nat.lt_succ_of_lt earlier, found⟩
      · rw [outputs] at now
        exact ⟨i, Nat.lt_succ_self _, now⟩

theorem success_evidence (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i))
    (id i : Nat) (ok : .result id (.returned true) ∈ seen i) :
    ∃ ch req, ((stateAt events i).env.calls id).map origin = some (ch, req) ∧
      Previously seen i (.invoked id ch req) ∧ Previously seen i (.receipt id) ∧
      (req.want = true → Previously seen i (.settled id (.returned true))) := by
  have linked := infinite_refinement events actual seen start runs
  have outputs (n : Nat) := congrArg Prod.snd (linked n).2
  have step := runs i
  rw [(linked i).1] at step
  obtain ⟨q, found, _, written, decision⟩ := justified_success _ _ _ _ _ step ok
  have earlier := evidence_origin events seen outputs id
  refine ⟨q.channel, q.request, ?_, earlier _ i ?_, earlier _ i ?_, fun want => earlier _ i ?_⟩
  · rw [found]; rfl
  · simp [found, evidence]
  · simp [found, evidence, written]
  · simp [found, evidence, decision want]

end SSH
