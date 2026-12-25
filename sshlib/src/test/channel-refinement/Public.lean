/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Public history rules for API outcomes, exits and protocol violations.
-/
import Decisions
import Failures
import Exits

namespace SSH

theorem observed_result (obs : List Observation) (id : Nat) (out : Outcome)
    (shown : .result id out ∈ visible obs) : .result id out ∈ obs := by
  obtain ⟨o, mem, eq⟩ := List.mem_filterMap.mp shown
  split at eq <;> cases eq
  exact mem

theorem observed_exit (obs : List Observation) (ch : Nat) (x : Exit)
    (shown : .exit ch x ∈ visible obs) : .exit ch x ∈ obs := by
  obtain ⟨o, mem, eq⟩ := List.mem_filterMap.mp shown
  split at eq <;> cases eq
  exact mem

theorem observed_violation (obs : List Observation) (n : Nat)
    (shown : .violation n ∈ visible obs) : .violation n ∈ obs := by
  obtain ⟨o, mem, eq⟩ := List.mem_filterMap.mp shown
  split at eq <;> cases eq
  exact mem

set_option maxHeartbeats 1200000

def fromPeer (ev : Event) (seen : List Observation) : Prop :=
  ∀ o ∈ seen, match o with
    | .violation n => permittedViolation n ev
    | .settled _ .cancelled => False
    | _ => True

theorem peer_source (w : Abstract) (ev : Event) : fromPeer ev (abstractStep w ev).2 := by
  change fromPeer ev (referenceRun w.bank (schedule w.env ev)).2.2
  cases ev <;>
    simp only [schedule, Env.dispatch, Env.offer, Env.writer, Env.receipt, Env.resume,
      Env.finish, Env.updateCall, Env.failWrites, Env.incoming, Env.report,
      Env.enqueue, Env.violation, Env.close, Env.reply, Env.settle, abort,
      retire, pure, bind, Script.bind, Id.run, referenceRun] <;>
    repeat' first
      | simp only [referenceRun]
      | split
  all_goals simp [fromPeer, permittedViolation]

theorem published_once {e : Env} {ev : Event} {p : Projection} (ok : permits e ev p)
    (id : Nat) (x : Outcome) (mem : (id, x) ∈ p.2) :
    e.results id = none ∧ p.1 id ≠ none := by
  rcases p with ⟨after, _ | ⟨⟨n, y⟩, _ | ⟨_, _⟩⟩⟩
  · simp at mem
  · simp at mem
    rcases mem with ⟨rfl, rfl⟩
    change e.results id = none ∧ after = put e.results id (some x) ∧ _ at ok
    exact ⟨ok.1, by simp [ok.2.1, put]⟩
  · exact False.elim ok

variable {events : Nat → Event} {seen : Nat → List Observation}
  (outputs : ∀ i, (abstractStep (stateAt events i) (events i)).2 = seen i)

include outputs in
theorem publication_step (i id : Nat) (out : Outcome) (obs : .result id out ∈ seen i) :
    (stateAt events i).env.results id = none ∧ (stateAt events (i + 1)).env.results id ≠ none := by
  rw [← outputs] at obs
  exact published_once (published (stateAt events i) (events i)) id out
    (List.mem_filterMap.mpr ⟨_, obs, rfl⟩)

include outputs in
theorem final_result (i id : Nat) (out : Outcome) (obs : .result id out ∈ seen i)
    (j : Nat) (later : i < j) : ∀ other, .result id other ∉ visible (seen j) := by
  have done : (stateAt events j).env.results id ≠ none := by
    change i + 1 ≤ j at later
    induction later with
    | refl => exact (publication_step outputs i id out obs).2
    | @step k _ ih => exact result_kept _ _ _ (published (stateAt events k) (events k)) id ih
  intro other again
  exact done (publication_step outputs j id other (observed_result _ _ _ again)).1

include outputs in
theorem invoked_before (id i : Nat) (q : Invocation) (call : (stateAt events i).env.calls id = some q) :
    ∃ k, k < i ∧ .invoke id q.channel q.request ∈ visible (seen k) := by
  obtain ⟨k, earlier, entered⟩ := evidence_origin events seen outputs id
    (.invoked id q.channel q.request) i (by simp [evidence, call])
  exact ⟨k, earlier, List.mem_filterMap.mpr ⟨_, entered, rfl⟩⟩

include outputs in
theorem explained_result (i id : Nat) (q : Invocation) (call : (stateAt events i).env.calls id = some q)
    (c : Nat) (input : events i = .resume id) (earlier : earlierFailure events i id q.channel c) :
    permittedResult events (fun j => visible (seen j)) (openings events)
      (fun j => admissionAt (seen j)) i id (.failed c) := by
  obtain ⟨k, ki, invoked⟩ := invoked_before outputs id i q call
  exact ⟨k, q.channel, q.request, ki, invoked, input, earlier⟩

include outputs in
theorem public_result {actual : Nat → Concrete} (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i))
    (i id : Nat) (out : Outcome) (obs : .result id out ∈ seen i) :
    permittedResult events (fun j => visible (seen j)) (openings events)
      (fun j => admissionAt (seen j)) i id out := by
  have current := runs i
  rw [(infinite_refinement events actual seen start runs i).1] at current
  have rule := allowed_result _ _ _ _ _ _ current obs
  have errors := failure_history events i
  generalize input : events i = ev at rule
  cases rule with
  | cancel =>
      cases call : (stateAt events i).env.calls id with
      | none =>
          rw [← outputs, input] at obs
          simp [abstractStep, schedule, Env.finish, call, referenceRun] at obs
      | some q =>
          obtain ⟨k, ki, entered⟩ := invoked_before outputs id i q call
          exact ⟨k, q.channel, q.request, ki, entered, input⟩
  | refused q call phase =>
      obtain ⟨k, ki, entered⟩ := invoked_before outputs id i q call
      exact ⟨k, q.channel, q.request, ki, entered, input, local_refusal outputs id i q call phase⟩
  | error q c call failed =>
      exact explained_result outputs i id q call c input ((errors.2.2 id q call).1 c failed)
  | disconnected q c call _ stopped =>
      exact explained_result outputs i id q call c input (errors.2.1 c stopped id q.channel)
  | lost q c call _ _ stopped =>
      exact explained_result outputs i id q call c input (errors.1 c stopped id q.channel)
  | sent q call _ receipt silent =>
      obtain ⟨k, ki, entered⟩ := invoked_before outputs id i q call
      obtain ⟨a, peer, s, ack, grant, before, sa, ai, packet, written⟩ :=
        receipted_call outputs id i q call receipt
      exact ⟨k, q.channel, q.request, ki, entered, input,
        .inr ⟨a, peer, s, ack, grant, before, sa, ai, packet, written, .inl ⟨silent, rfl⟩⟩⟩
  | decided q _ call _ written wanted settled =>
      cases out with
      | failed c =>
          exact explained_result outputs i id q call c input ((errors.2.2 id q call).2 c settled)
      | returned ok =>
          obtain ⟨k, ki, entered⟩ := invoked_before outputs id i q call
          exact ⟨k, q.channel, q.request, ki, entered, input,
            peer_decision outputs start runs id i q ok call written wanted settled⟩
      | cancelled =>
          have source := evidence_origin events seen outputs id (.settled id .cancelled) i
            (by simp [evidence, call, settled])
          obtain ⟨j, _, member⟩ := source
          rw [← outputs] at member
          exact False.elim (peer_source _ _ (.settled id .cancelled) member)

theorem public_exit {actual : Nat → Concrete} (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i))
    (i ch : Nat) (x : Exit) (shown : .exit ch x ∈ visible (seen i)) :
    permittedExit events (openings events) i ch x ∧
      ∀ j, i < j → ∀ y, .exit ch y ∉ visible (seen j) := by
  obtain ⟨source, later⟩ := exit_once events actual seen start runs ch i x (observed_exit _ _ _ shown)
  refine ⟨?_, fun j lt y again => (later j lt).2 y (observed_exit _ _ _ again)⟩
  rw [(infinite_refinement events actual seen start runs i).1] at source
  generalize input : events i = ev at source
  cases source with
  | cancel => exact input
  | close => exact .inl input
  | finish => exact .inr input
  | incoming n want l value found session _ =>
      have same : l.localId = n := by simpa using List.find?_some found
      have present : l.binding ∈ (stateAt events i).env.live.map Link.binding :=
        List.mem_map.mpr ⟨l, List.mem_of_find?_eq_some found, rfl⟩
      obtain ⟨h, hi, created⟩ := created_before events _ i present
      exact ⟨h, n, l.peer, want, by simpa [Link.binding, session, same] using created, hi, input⟩

theorem public_history (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i)) :
    publicRules events (fun i => visible (seen i)) := by
  have linked := infinite_refinement events actual seen start runs
  have equal (i : Nat) : (abstractStep (stateAt events i) (events i)).2 = seen i :=
    congrArg Prod.snd (linked i).2
  refine ⟨openings events, fun i => admissionAt (seen i), public_packets events seen equal,
    ?_, public_exit start runs, ?_⟩
  · intro i id out shown
    have obs := observed_result _ _ _ shown
    exact ⟨public_result equal start runs i id out obs, final_result equal i id out obs⟩
  · intro i n shown
    have obs := observed_violation _ _ shown
    rw [← equal] at obs
    exact peer_source _ _ (.violation n) obs

end SSH
