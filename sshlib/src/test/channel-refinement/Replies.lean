/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  End-to-end ownership for each peer SUCCESS or FAILURE that resolves a
  request. The caller need not be active, or ever resume.
-/
import Queue

namespace SSH

theorem reachable_ownership (events : Nat → Event) (seen : Nat → List Observation)
    (outputs : ∀ i, (abstractStep (stateAt events i) (events i)).2 = seen i)
    (i : Nat) (live : (stateAt events i).env.disconnected = none) :
    Coherent (ledger (stateAt events i).bank (stateAt events i).env) (Previously seen i) := by
  induction i with
  | zero =>
      exact ⟨fun _ _ => rfl, (fun _ h => nomatch h), (fun _ h => nomatch h),
        (fun _ _ h => nomatch h), fun _ h => nomatch h⟩
  | succ i ih =>
      have step := ledger_boundary (stateAt events i) (events i) live
      have before := ih step.1
      have extended := before.later (Previously seen (i + 1)) (by
        rintro _ ⟨j, lt, found⟩
        exact ⟨j, Nat.lt_succ_of_lt lt, found⟩)
      apply extended.preserved _ _ step.2
      intro obs now
      exact ⟨i, Nat.lt_succ_self _, (outputs i) ▸ now⟩

theorem WireStep.fromQueue {w : Abstract} {ev : Event} {v : Port}
    (step : WireStep w ev v) (p : Packet) (sent : .writing p ∈ v.2.2) : p ∈ w.env.queue := by
  cases step <;> simp_all [appendPacket]

/-- Each peer decision resolved exactly the caller whose own request was
    previously sent on this generation, to its remote channel number. -/
theorem reply_ownership (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i))
    (id i : Nat) (ok : Bool) (reply : .settled id (.returned ok) ∈ seen i) :
    ∃ l r queued sent, events i = .reply l.localId ok ∧
      (stateAt events i).env.byLocal l.localId = some l ∧
      ((stateAt events i).env.calls id).map origin = some (l.generation, r) ∧
      ((stateAt events i).bank l.generation).queue = .owed ⟨id, kindOf r.name⟩ ∧
      r.want = true ∧ queued < sent ∧ sent < i ∧
      Previously seen queued (.invoked id l.generation r) ∧
      .queued (.request l.generation l.peer id r) ∈ seen queued ∧
      .writing (.request l.generation l.peer id r) ∈ seen sent := by
  have linked := infinite_refinement events actual seen start runs
  have outputs (j : Nat) : (abstractStep (stateAt events j) (events j)).2 = seen j :=
    congrArg Prod.snd (linked j).2
  have trace : WireTrace events seen := by
    intro j
    rw [← outputs]
    exact wire_boundary _ _
  obtain ⟨n, l, k, event, found, owed⟩ :=
    (trace i).decided id ok (List.mem_filter.mpr ⟨reply, rfl⟩)
  have number : l.localId = n := by simpa using List.find?_some found
  subst n
  have live : (stateAt events i).env.disconnected = none := by
    cases stop : (stateAt events i).env.disconnected with
    | none => rfl
    | some c =>
        rw [← outputs i, event] at reply
        simp [abstractStep, schedule, stop, referenceRun] at reply
  have coherent := reachable_ownership events seen outputs i live
  obtain ⟨r, want, kind, s, earlier, written⟩ :=
    coherent.issued l (List.mem_of_find?_eq_some found) _ owed
  have queued := (trace s).fromQueue (.request l.generation l.peer id r)
    (List.mem_filter.mpr ⟨written, rfl⟩)
  obtain ⟨j, js, inQueue⟩ := queued_before events seen trace _ s queued
  obtain ⟨_, q, called, label⟩ := (trace j).admitted l.generation l.peer id r
    (List.mem_filter.mpr ⟨inQueue, rfl⟩)
  refine ⟨l, r, j, s, event, found, ?_, ?_, want, js, earlier, ?_, inQueue, written⟩
  · apply stable_call events id j i _ (Nat.le_of_lt (Nat.lt_trans js earlier))
    rw [called, Option.map_some, label]
  · rw [kind]
    exact owed
  · apply evidence_origin events seen outputs id
    change (q.channel, q.request) = _ at label
    simp [evidence, called, Prod.mk.inj label]

end SSH
