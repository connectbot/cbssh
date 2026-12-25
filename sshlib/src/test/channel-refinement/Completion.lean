/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  State the delivery obligation using observations alone. The caller
  does not have to inspect a hidden readiness flag to use the theorem.
-/
import Delivery
import Decisions

namespace SSH

variable {events : Nat → Event} {seen : Nat → List Observation}
  (outputs : ∀ i, (abstractStep (stateAt events i) (events i)).2 = seen i)

include outputs in
theorem recorded_receipt (id ack i : Nat) (recorded : .receipt id ∈ seen ack) (later : ack < i) :
    ∃ q, (stateAt events i).env.calls id = some q ∧ q.written = true := by
  change ack + 1 ≤ i at later
  induction later with
  | refl =>
      have trace := wire_trace outputs
      obtain ⟨event, ch, peer, req, active⟩ :=
        (trace ack).receipted id (List.mem_filter.mpr ⟨recorded, rfl⟩)
      obtain ⟨_, sa, _, a, earlier, queued⟩ := selected_before _ _ trace _ ack active
      obtain ⟨_, q, called, label⟩ :=
        (trace a).admitted ch peer id req (List.mem_filter.mpr ⟨queued, rfl⟩)
      have source := stable_call events id a ack _ (Nat.le_of_lt (Nat.lt_trans earlier sa))
        (by rw [called, Option.map_some, label])
      obtain ⟨r, found, _⟩ := Option.map_eq_some_iff.mp source
      exact ⟨{ r with written := true }, by
        simp [stateAt, event, abstractStep, schedule, Env.receipt, Env.updateCall, referenceRun,
          active, found, put], rfl⟩
  | @step k _ ih =>
      obtain ⟨q, called, written⟩ := ih
      obtain ⟨r, found, kept, _⟩ := retention_step (stateAt events k) (events k) id q called
      exact ⟨r, found, kept written⟩

theorem record_peer (w : Abstract) (id n : Nat) (b : Bool) (l : Link) (q : Invocation)
    (call : w.env.calls id = some q) (found : w.env.byLocal n = some l)
    (owed : (w.bank l.generation).queue = .owed ⟨id, kindOf q.request.name⟩)
    (said : .settled id (.returned b) ∈ (abstractStep w (.reply n b)).2) :
    ∃ r, (abstractStep w (.reply n b)).1.env.calls id = some r ∧ r.decision = some (.returned b) := by
  by_cases stopped : (w.env.protocolError || w.env.disconnected.isSome) = true
  · simp [abstractStep, schedule, stopped, referenceRun] at said
  cases session : l.session with
  | false =>
      simp [abstractStep, schedule, stopped, Env.reply, found, session, pure, Env.violation,
        referenceRun] at said
  | true =>
      exact ⟨{ q with decision := some (.returned b) }, by
        simp [abstractStep, schedule, stopped, Env.reply, found, session, pure, bind, Script.bind,
          referenceRun, Spec.step, owed, Env.settle, Env.updateCall, call, put], rfl⟩

theorem recorded_decision {actual : Nat → Concrete} (start : actual 0 = image initial)
    (runs : ∀ i, routedStep (actual i) (events i) = some (actual (i + 1), seen i))
    (id d i : Nat) (b : Bool) (answer : .settled id (.returned b) ∈ seen d) (later : d < i) :
    ∃ q, (stateAt events i).env.calls id = some q ∧ q.phase = .admitted ∧
      q.request.want = true ∧ q.decision = some (.returned b) := by
  have core := routed_execution events actual seen start runs
  have linked := infinite_refinement events actual seen start core
  obtain ⟨l, req, _, _, peer, found, called, owed, wanted, _⟩ :=
    reply_ownership events actual seen start core id d b answer
  have atReply := (reachable_slots events d l.generation id (by simp [slots, owed, owner])).1
  have accepted := stays_final events id d i .admitted (Nat.le_of_lt later)
    (by simp) (by simp) atReply
  have fromCall := stable_call events id d i _ (Nat.le_of_lt later) called
  have stored : ∃ r, (stateAt events i).env.calls id = some r ∧
      r.decision = some (.returned b) := by
    clear accepted fromCall
    change d + 1 ≤ i at later
    induction later with
    | refl =>
        obtain ⟨q, call, same⟩ := Option.map_eq_some_iff.mp called
        have packet : q.request = req := congrArg Prod.snd same
        rw [stateAt, peer]
        apply record_peer _ _ _ _ l q call found
        · rw [packet, owed]
        · rw [← peer, (linked d).2]
          exact answer
    | @step k before ih =>
        obtain ⟨q, call, settled⟩ := ih
        obtain ⟨r, after, _, keep⟩ := retention_step (stateAt events k) (events k) id q call
        refine ⟨r, after, ?_⟩
        rcases keep with same | ⟨other, again⟩
        · exact same.trans settled
        · rw [(linked k).2] at again
          exact False.elim ((settlement_once events actual seen start runs d id _ answer).2 k before other again)
  obtain ⟨q, call, settled⟩ := stored
  rw [call, Option.map_some] at fromCall
  have packet : q.request = req := congrArg Prod.snd (Option.some.inj fromCall)
  exact ⟨q, call, by simpa [phases, call] using accepted, packet ▸ wanted, settled⟩

theorem pending_step {e : Env} {ev : Event} {p : Projection}
    (ok : permits e ev p) (id : Nat) (waiting : e.results id = none)
    (silent : ∀ value, (id, value) ∉ p.2) : p.1 id = none := by
  rcases p with ⟨after, _ | ⟨⟨n, x⟩, _ | ⟨_, _⟩⟩⟩
  · change after = e.results at ok
    exact ok ▸ waiting
  · change _ ∧ after = put e.results n (some x) ∧ Allowed e n ev x at ok
    have ne : id ≠ n := by
      intro same
      subst n
      exact silent x (by simp)
    simp [ok.2.1, put, ne, waiting]
  · exact False.elim ok

include outputs in
theorem waiting_before (j id : Nat) (silent : ∀ k, k < j → ∀ value, .result id value ∉ seen k) :
    (stateAt events j).env.results id = none := by
  induction j with
  | zero => rfl
  | succ j ih =>
      apply pending_step (published (stateAt events j) (events j)) id
        (ih (fun k lt => silent k (Nat.lt_succ_of_lt lt)))
      intro value delivered
      obtain ⟨obs, mem, same⟩ := List.mem_filterMap.mp delivered
      rw [outputs] at mem
      apply silent j (Nat.lt_succ_self j) value
      split at same <;> cases same
      exact mem

/-- A reply, receipt and resumption after both are enough. The reply and
    receipt may arrive in either order. A history containing a previous
    cancellation or result is excluded by the last premise. -/
theorem peer_delivery (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, routedStep (actual i) (events i) = some (actual (i + 1), seen i))
    (id d ack j : Nat) (ok : Bool) (answer : .settled id (.returned ok) ∈ seen d)
    (receipt : .receipt id ∈ seen ack) (responded : d < j) (written : ack < j)
    (scheduled : events j = .resume id)
    (waiting : ∀ k, k < j → ∀ value, .result id value ∉ seen k) :
    seen j = [.result id (.returned ok)] := by
  have core := routed_execution events actual seen start runs
  have linked := infinite_refinement events actual seen start core
  have same (k : Nat) : (abstractStep (stateAt events k) (events k)).2 = seen k :=
    congrArg Prod.snd (linked k).2
  obtain ⟨q, call, admitted, want, decision⟩ :=
    recorded_decision start runs id d j ok answer responded
  obtain ⟨r, found, wrote⟩ := recorded_receipt same id ack j receipt written
  have equal := Option.some.inj (call.symm.trans found)
  subst r
  have ready : Committed (stateAt events j).env id (.returned ok) :=
    ⟨q, call, admitted, wrote, by simp [want, decision]⟩
  have pending := waiting_before same j id waiting
  rw [← same, scheduled]
  simp [abstractStep, schedule, referenceRun, ready.resume, Env.finish, call, pending]

end SSH
