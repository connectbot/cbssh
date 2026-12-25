/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Prove the public packet contract using a single sequence of authorizations
  and a single assignment of local and peer numbers for the whole history.
-/
import Bindings
import Stream
import Cancellation

namespace SSH

section
variable {w : Abstract} {ev : Event} {v : Port}

theorem WireStep.request_binding (step : WireStep w ev v) (ch peer id : Nat) (r : Request)
    (sent : .queued (.request ch peer id r) ∈ v.2.2) :
    ∃ n, (⟨ch, n, peer, true⟩ : Binding) ∈ w.env.live.map Link.binding := by
  cases step <;> simp [appendPacket] at sent
  case request i q l _ found _ _ session _ =>
    obtain ⟨rfl, rfl, rfl, rfl⟩ := sent
    have gen : l.generation = q.channel := by simpa using List.find?_some found
    exact ⟨l.localId, List.mem_map.mpr ⟨l, List.mem_of_find?_eq_some found,
      by simp [Link.binding, gen, session]⟩⟩

theorem WireStep.answer_binding (step : WireStep w ev v) (peer : Nat) (ok : Bool)
    (sent : .queued (.answer peer ok) ∈ v.2.2) :
    ∃ ch n session report, (⟨ch, n, peer, session⟩ : Binding) ∈ w.env.live.map Link.binding ∧
      ev = .incoming n true report ∧ ok = (session && report.isSome) := by
  cases step <;> simp [appendPacket] at sent
  case answer n report l found _ =>
    obtain ⟨rfl, rfl⟩ := sent
    have localId : l.localId = n := by simpa using List.find?_some found
    exact ⟨l.generation, n, l.session, report,
      List.mem_map.mpr ⟨l, List.mem_of_find?_eq_some found,
        by simp [Link.binding, localId]⟩, rfl, rfl⟩

theorem Movement.before_output {e : Env} {f : Flow} (m : Movement e f) (p : Packet)
    (now : f.2.2.1 = some p) : f.2.2.2 = [] := by
  cases m <;> simp_all

end

theorem authorized_packet (events : Nat → Event) (seen : Nat → List Observation)
    (outputs : ∀ i, (abstractStep (stateAt events i) (events i)).2 = seen i)
    (i : Nat) (p : Packet) (now : admissionAt (seen i) = some p) :
    authorized events (fun j => visible (seen j)) (openings events) i p ∧
    traffic (visible (seen i)) = [] := by
  have step := wire_boundary (stateAt events i) (events i)
  have move := flow_boundary (stateAt events i) (events i)
  rw [outputs] at step move
  refine ⟨?_, move.before_output p now⟩
  cases p with
  | answer peer ok =>
      obtain ⟨ch, n, session, report, binding, input, answer⟩ :=
        step.answer_binding peer ok (granted now)
      obtain ⟨s, earlier, created⟩ := created_before events _ i binding
      exact ⟨s, ch, n, session, report, created, earlier, input, answer⟩
  | request ch peer id req =>
      obtain ⟨n, binding⟩ := step.request_binding ch peer id req (granted now)
      obtain ⟨s, _, created⟩ := created_before events _ i binding
      obtain ⟨dispatch, q, found, label⟩ := step.admitted ch peer id req (granted now)
      have evidenceOfCall : .invoked id ch req ∈ evidence id ((stateAt events i).env.calls id) := by
        change (q.channel, q.request) = _ at label
        simp [evidence, found, Prod.mk.inj label]
      obtain ⟨k, ki, called⟩ := evidence_origin events seen outputs id _ i evidenceOfCall
      have reg := registry_boundary (stateAt events k) (events k)
      rw [outputs] at reg
      have bound : ch < (stateAt events k).env.next :=
        reg.known ch (List.mem_filterMap.mpr ⟨_, called, rfl⟩)
      have sk : s < k := by
        apply Nat.lt_of_not_ge
        intro ks
        have bad := Nat.lt_of_lt_of_le bound (generations_increase events k s ks)
        have eq : (stateAt events s).env.next = ch := (opening_source events s _ created).2.1
        exact Nat.lt_irrefl ch (eq ▸ bad)
      exact ⟨dispatch, s, n, k, created, sk, ki, List.mem_filterMap.mpr ⟨_, called, rfl⟩⟩

theorem queued_admitted (w : Abstract) (id ch peer : Nat) (r : Request)
    (queued : .queued (.request ch peer id r) ∈ (abstractStep w (.dispatch id none)).2) :
    phases (abstractStep w (.dispatch id none)).1.env.calls id = some .admitted := by
  simp only [abstractStep, schedule, Env.dispatch, Env.offer, Env.updateCall, Env.enqueue,
    pure, bind, Script.bind] at queued ⊢
  repeat' first | split at queued | simp only [referenceRun] at queued
  all_goals simp_all [referenceRun, phases, put]

theorem no_repeated_grant (events : Nat → Event) (seen : Nat → List Observation)
    (outputs : ∀ i, (abstractStep (stateAt events i) (events i)).2 = seen i)
    (i j id c d a b : Nat) (r s : Request) (before : i < j)
    (first : admissionAt (seen i) = some (.request c a id r))
    (second : admissionAt (seen j) = some (.request d b id s)) : False := by
  have step := wire_boundary (stateAt events j) (events j)
  rw [outputs] at step
  have selected := step.after_selection d b id s (granted second)
  have admitted : phases (stateAt events (i + 1)).env.calls id = some .admitted := by
    have dispatch : events i = .dispatch id none :=
      (authorized_packet events seen outputs i _ first).1.1
    have packet := (List.mem_filter.mp (granted first)).1
    rw [← outputs, dispatch] at packet
    rw [stateAt, dispatch]
    exact queued_admitted _ _ _ _ _ packet
  have still : phases (stateAt events j).env.calls id = some .admitted := by
    clear second step selected
    change i + 1 ≤ j at before
    induction before with
    | refl => exact admitted
    | @step k _ ih =>
        rcases phases_step (stateAt events k) (events k) id .admitted ih with same | h | h
        · exact same
        · cases h.1
        · cases h.1
  rw [still] at selected
  contradiction

theorem public_packets (events : Nat → Event) (seen : Nat → List Observation)
    (outputs : ∀ i, (abstractStep (stateAt events i) (events i)).2 = seen i) :
    permittedPackets events (fun i => visible (seen i)) (openings events)
      (fun i => admissionAt (seen i)) := by
  refine ⟨allocation_order events, authorized_packet events seen outputs, ?_, ?_⟩
  · intro i j id c d a b r s first second
    rcases Nat.lt_trichotomy i j with before | same | after
    · exact False.elim (no_repeated_grant events seen outputs i j id c d a b r s before first second)
    · exact same
    · exact False.elim (no_repeated_grant events seen outputs j i id d c b a s r after second first)
  · intro n
    obtain ⟨rest, eq, _⟩ := fifo_prefix events seen outputs n
    exact ⟨rest, eq⟩

end SSH
