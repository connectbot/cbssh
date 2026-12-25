/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Link a Boolean API result to the same authorization that accounts for its
  public packet. Selection must precede the receipt and the peer decision.
-/
import PacketHistory

namespace SSH

theorem unique_opening (events : Nat → Event) (i j : Nat) (a b : Binding)
    (first : openings events i = some a) (second : openings events j = some b)
    (generation : a.generation = b.generation) : a = b := by
  have increasing := (allocation_order events).2
  rcases Nat.lt_trichotomy i j with before | rfl | after
  · exact False.elim ((Nat.ne_of_lt (increasing i j a b before first second)) generation)
  · exact Option.some.inj (first.symm.trans second)
  · exact False.elim ((Nat.ne_of_lt (increasing j i b a after second first)) generation.symm)

variable {events : Nat → Event} {seen : Nat → List Observation}
  (outputs : ∀ i, (abstractStep (stateAt events i) (events i)).2 = seen i)

include outputs in
theorem wire_trace : WireTrace events seen := by
  intro i
  rw [← outputs]
  exact wire_boundary _ _

include outputs in
theorem receipted_call (id i : Nat) (q : Invocation)
    (call : (stateAt events i).env.calls id = some q) (received : q.written = true) :
    ∃ a peer sent ack, admissionAt (seen a) = some (.request q.channel peer id q.request) ∧
      a < sent ∧ sent < ack ∧ ack < i ∧ .send peer q.request ∈ visible (seen sent) ∧
      events ack = .receipt := by
  have trace := wire_trace outputs
  obtain ⟨r, ri, receipt⟩ := evidence_origin events seen outputs id (.receipt id) i
    (by simp [evidence, call, received])
  obtain ⟨ack, ch, peer, packet, active⟩ :=
    (trace r).receipted id (List.mem_filter.mpr ⟨receipt, rfl⟩)
  obtain ⟨s, sr, sent, a, as_, queued⟩ := selected_before _ _ trace _ r active
  obtain ⟨_, originCall, found, label⟩ := (trace a).admitted ch peer id packet
    (List.mem_filter.mpr ⟨queued, rfl⟩)
  have ai := Nat.lt_trans as_ (Nat.lt_trans sr ri)
  have same := stable_call events id a i (ch, packet) (Nat.le_of_lt ai)
    (by rw [found, Option.map_some, label])
  rw [call, Option.map_some] at same
  obtain ⟨rfl, rfl⟩ := Prod.mk.inj (Option.some.inj same)
  exact ⟨a, peer, s, r, grant_of_queued (trace a) queued, as_, sr, ri,
    List.mem_filterMap.mpr ⟨_, sent, rfl⟩, ack⟩

include outputs in
theorem confirmed_call {actual : Nat → Concrete} (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i))
    (id i a peer : Nat) (q : Invocation) (ok : Bool)
    (call : (stateAt events i).env.calls id = some q)
    (grant : admissionAt (seen a) = some (.request q.channel peer id q.request))
    (reply : q.decision = some (.returned ok)) :
    ∃ h n sent d, openings events h = some ⟨q.channel, n, peer, true⟩ ∧ h < a ∧
      a < sent ∧ sent < d ∧ d < i ∧ .send peer q.request ∈ visible (seen sent) ∧
      events d = .reply n ok := by
  obtain ⟨d, di, decided⟩ := evidence_origin events seen outputs id (.settled id (.returned ok)) i
    (by simp [evidence, call, reply])
  obtain ⟨l, r, k, s, input, live, _, _, _, ks, sd, _, queued, written⟩ :=
    reply_ownership events actual seen start runs id d ok decided
  have issued := grant_of_queued (wire_trace outputs k) queued
  have same : k = a := (public_packets events seen outputs).2.2.1 _ _ _ _ _ _ _ _ _ issued grant
  subst k
  have eq := Packet.request.inj (Option.some.inj (issued.symm.trans grant))
  rw [eq.2.1, eq.2.2.2] at written
  obtain ⟨_, h, n, atCall, created, before, earlier, _⟩ :=
    (authorized_packet events seen outputs a _ grant).1
  have present : l.binding ∈ (stateAt events d).env.live.map Link.binding :=
    List.mem_map.mpr ⟨l, List.mem_of_find?_eq_some live, rfl⟩
  obtain ⟨born, _, came⟩ := created_before events _ d present
  have address := unique_opening events born h _ _ came created eq.1
  have name : l.localId = n := congrArg Binding.localId address
  exact ⟨h, n, s, d, created, Nat.lt_trans before earlier, ks, sd, di,
    List.mem_filterMap.mpr ⟨_, written, rfl⟩, name ▸ input⟩

theorem stays_final (events : Nat → Event) (id i j : Nat) (p : Phase) (later : i ≤ j)
    (submitted : p ≠ .submitted) (selected : p ≠ .selected)
    (phase : phases (stateAt events i).env.calls id = some p) :
    phases (stateAt events j).env.calls id = some p := by
  induction later with
  | refl => exact phase
  | @step k _ ih =>
      rcases phases_step (stateAt events k) (events k) id p ih with same | h | h
      · exact same
      · exact False.elim (submitted h.1)
      · exact False.elim (selected h.1)

include outputs in
theorem local_refusal (id i : Nat) (q : Invocation)
    (call : (stateAt events i).env.calls id = some q) (refused : q.phase = .refused) :
    permittedReturn events (fun j => visible (seen j)) (openings events)
      (fun j => admissionAt (seen j)) i id q.channel q.request false := by
  refine .inl ⟨rfl, ?_⟩
  intro j ch peer r grant
  have phase : phases (stateAt events i).env.calls id = some .refused := by
    simp [phases, call, refused]
  rcases Nat.lt_or_ge j i with earlier | later
  · have dispatch : events j = .dispatch id none :=
      (authorized_packet events seen outputs j _ grant).1.1
    have sent := (List.mem_filter.mp (granted grant)).1
    rw [← outputs, dispatch] at sent
    have active : phases (stateAt events (j + 1)).env.calls id = some .admitted := by
      rw [stateAt, dispatch]
      exact queued_admitted _ _ _ _ _ sent
    rw [stays_final events id (j + 1) i _ earlier (by decide) (by decide) active] at phase
    contradiction
  · have selected := (wire_trace outputs j).after_selection ch peer id r (granted grant)
    rw [stays_final events id i j _ later (by decide) (by decide) phase] at selected
    contradiction

include outputs in
theorem peer_decision {actual : Nat → Concrete} (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i))
    (id i : Nat) (q : Invocation) (ok : Bool)
    (call : (stateAt events i).env.calls id = some q)
    (written : q.written = true) (wanted : q.request.want = true)
    (reply : q.decision = some (.returned ok)) :
    permittedReturn events (fun j => visible (seen j)) (openings events)
      (fun j => admissionAt (seen j)) i id q.channel q.request ok := by
  obtain ⟨a, peer, s, ack, grant, before, sa, ai, packet, receipt⟩ :=
    receipted_call outputs id i q call written
  obtain ⟨h, n, t, d, created, ha, earlier, td, di, sent, decision⟩ :=
    confirmed_call outputs start runs id i a peer q ok call grant reply
  rcases Nat.lt_or_ge s t with st | ts
  · exact .inr ⟨a, peer, s, ack, grant, before, sa, ai, packet, receipt,
      .inr ⟨wanted, h, n, d, created, ha, Nat.lt_trans st td, di, decision⟩⟩
  · exact .inr ⟨a, peer, t, ack, grant, earlier, Nat.lt_of_le_of_lt ts sa, ai, sent, receipt,
      .inr ⟨wanted, h, n, d, created, ha, td, di, decision⟩⟩

end SSH
