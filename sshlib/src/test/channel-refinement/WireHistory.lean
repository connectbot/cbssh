/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Trace-level causality for the peer, writer and request caller.
-/
import Wire

namespace SSH
namespace WireStep

variable {w : Abstract} {ev : Event} {v : Port}

theorem queued (step : WireStep w ev v) (p : Packet) (mem : p ∈ v.1) :
    p ∈ w.env.queue ∨ .queued p ∈ v.2.2 := by
  cases step <;> simp_all [appendPacket]

theorem selected (step : WireStep w ev v) (p : Packet) (active : v.2.1 = some p) :
    w.env.active = some p ∨ (.writing p ∈ v.2.2 ∧ p ∈ w.env.queue) := by
  cases step <;> simp_all [appendPacket]

theorem receipted (step : WireStep w ev v) (id : Nat) (mem : .receipt id ∈ v.2.2) :
    ev = .receipt ∧ ∃ ch peer req, w.env.active = some (.request ch peer id req) := by
  cases step <;> simp_all [appendPacket]

theorem decided (step : WireStep w ev v) (id : Nat) (ok : Bool)
    (mem : .settled id (.returned ok) ∈ v.2.2) :
    ∃ n l k, ev = .reply n ok ∧ w.env.byLocal n = some l ∧
      (w.bank l.generation).queue = .owed ⟨id, k⟩ := by
  cases step <;> simp [appendPacket] at mem
  case reply n b l t found session owing =>
    rcases t with ⟨i, k⟩
    rcases mem with ⟨rfl, rfl⟩
    exact ⟨n, l, k, rfl, found, owing⟩

theorem admitted (step : WireStep w ev v) (ch peer id : Nat) (r : Request)
    (mem : .queued (.request ch peer id r) ∈ v.2.2) :
    ev = .dispatch id none ∧ ∃ q, w.env.calls id = some q ∧ origin q = (ch, r) := by
  cases step <;> simp [appendPacket] at mem
  case request i q l call _ _ _ _ _ =>
    rcases mem with ⟨rfl, rfl, rfl, rfl⟩
    exact ⟨rfl, q, call, rfl⟩

end WireStep

def WireTrace (events : Nat → Event) (seen : Nat → List Observation) : Prop :=
  ∀ i, WireStep (stateAt events i) (events i)
    (port ((stateAt events (i + 1)).env, seen i))

theorem queued_before (events : Nat → Event) (seen : Nat → List Observation)
    (trace : WireTrace events seen) (p : Packet) (i : Nat)
    (pending : p ∈ (stateAt events i).env.queue) :
    Previously seen i (.queued p) := by
  induction i with
  | zero => exact False.elim (List.not_mem_nil pending)
  | succ i ih =>
      rcases (trace i).queued p pending with prev | now
      · obtain ⟨j, earlier, found⟩ := ih prev
        exact ⟨j, Nat.lt_succ_of_lt earlier, found⟩
      · exact ⟨i, Nat.lt_succ_self _, (List.mem_filter.mp now).1⟩

theorem selected_before (events : Nat → Event) (seen : Nat → List Observation)
    (trace : WireTrace events seen) (p : Packet) (i : Nat)
    (active : (stateAt events i).env.active = some p) :
    ∃ j, j < i ∧ .writing p ∈ seen j ∧ Previously seen j (.queued p) := by
  induction i with
  | zero => cases active
  | succ i ih =>
      rcases (trace i).selected p active with prev | ⟨now, queued⟩
      · obtain ⟨j, earlier, found⟩ := ih prev
        exact ⟨j, Nat.lt_succ_of_lt earlier, found⟩
      · exact ⟨i, Nat.lt_succ_self _, (List.mem_filter.mp now).1, queued_before _ _ trace p i queued⟩

/-- The observed invocation, queued packet, writer choice and receipt are
    strictly ordered. If a peer decision is required, the corresponding
    SUCCESS must also precede the API result. It may precede the receipt. -/
theorem successful_trace (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i))
    (id i : Nat) (success : .result id (.returned true) ∈ seen i) :
    ∃ ch peer req queued written receipt,
      queued < written ∧ written < receipt ∧ receipt < i ∧
      Previously seen queued (.invoked id ch req) ∧
      .queued (.request ch peer id req) ∈ seen queued ∧
      .writing (.request ch peer id req) ∈ seen written ∧
      .receipt id ∈ seen receipt ∧
      (req.want = true → ∃ j n, j < i ∧ events j = .reply n true ∧
        .settled id (.returned true) ∈ seen j) := by
  have linked := infinite_refinement events actual seen start runs
  have outputs (j : Nat) : (abstractStep (stateAt events j) (events j)).2 = seen j :=
    congrArg Prod.snd (linked j).2
  have trace : WireTrace events seen := by
    intro j
    rw [← outputs]
    exact wire_boundary _ _
  obtain ⟨ch, req, stable, _, ⟨r, ri, received⟩, answered⟩ :=
    success_evidence events actual seen start runs id i success
  obtain ⟨_, c, peer, packet, active⟩ :=
    (trace r).receipted id (List.mem_filter.mpr ⟨received, rfl⟩)
  obtain ⟨s, sr, sent, a, as_, queued⟩ := selected_before _ _ trace _ r active
  obtain ⟨_, q, found, label⟩ := (trace a).admitted c peer id packet
    (List.mem_filter.mpr ⟨queued, rfl⟩)
  have ai := Nat.lt_trans as_ (Nat.lt_trans sr ri)
  have fromCall := stable_call events id a i (c, packet) (Nat.le_of_lt ai)
    (by rw [found, Option.map_some, label])
  rw [stable] at fromCall
  obtain ⟨rfl, rfl⟩ := Prod.mk.inj (Option.some.inj fromCall)
  refine ⟨ch, peer, req, a, s, r, as_, sr, ri, ?_, queued, sent, received, ?_⟩
  · apply evidence_origin events seen outputs id
    change (q.channel, q.request) = _ at label
    simp [evidence, found, Prod.mk.inj label]
  · intro want
    obtain ⟨j, ji, reply⟩ := answered want
    obtain ⟨n, _, _, event, _⟩ := (trace j).decided id true
      (List.mem_filter.mpr ⟨reply, rfl⟩)
    exact ⟨j, n, ji, event, reply⟩

end SSH
