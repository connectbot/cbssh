/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Match each exception to the affected request, the close of its own
  channel generation, or a failure of the shared writer or connection.
-/
import Bindings
import Obligations

namespace SSH

abbrev Causes := Nat → Nat → Nat → Prop

def sourced (p : Causes) (id : Nat) (q : Invocation) : Prop :=
  (∀ c, q.phase = .failed c → p id q.channel c) ∧ (∀ c, q.decision = some (.failed c) → p id q.channel c)

def sourcedCalls (p : Causes) (calls : Calls) : Prop :=
  ∀ id q, calls id = some q → sourced p id q

def sourcedFailures (p : Causes) (e : Env) : Prop :=
  (∀ c, e.writerFailure = some c → ∀ id ch, p id ch c) ∧
  (∀ c, e.disconnected = some c → ∀ id ch, p id ch c) ∧ sourcedCalls p e.calls

theorem sourced_put (p : Causes) (calls : Calls) (old : sourcedCalls p calls)
    (id : Nat) (x : Option Invocation) (ok : ∀ q, x = some q → sourced p id q) :
    sourcedCalls p (put calls id x) := by
  intro k q h
  unfold put at h
  split at h
  · rename_i same
    subst k
    exact ok q h
  · exact old k q h

theorem sourced_change (p : Causes) (calls : Calls) (old : sourcedCalls p calls)
    (id : Nat) (f : Invocation → Invocation)
    (ok : ∀ q, calls id = some q → sourced p id q → sourced p id (f q)) :
    sourcedCalls p (put calls id ((calls id).map f)) := by
  apply sourced_put _ _ old
  intro v h
  obtain ⟨q, found, rfl⟩ := Option.map_eq_some_iff.mp h
  exact ok q found (old id _ found)

def causes (p : Causes) (e : Env) : Event → Prop
  | .shutdown c | .writeFailure c => ∀ id ch, p id ch c
  | .prepareFailed id c | .dispatch id (some c) => ∀ ch, p id ch c
  | .remoteClose n c => ∀ l, e.byLocal n = some l → ∀ id, p id l.generation c
  | _ => True

theorem resume_failures (p : Causes) (e : Env) (id : Nat) (old : sourcedFailures p e) :
    sourcedFailures p (e.resume id).1 := by
  simp only [Env.resume, Env.finish]
  repeat' first | exact old | split

theorem refusal_failures (p : Causes) (e : Env) (id : Nat) (old : sourcedFailures p e) :
    sourcedFailures p (e.updateCall id (fun q => { q with phase := .refused })) := by
  refine ⟨old.1, old.2.1, ?_⟩
  apply sourced_change _ _ old.2.2
  exact fun _ _ h => ⟨(fun _ e => nomatch e), h.2⟩

theorem offer_failures (p : Causes) (w : Abstract) (id : Nat) (q : Invocation)
    (l : Link) (err : Option Nat) (old : sourcedFailures p w.env)
    (env : causes p w.env (.dispatch id err)) :
    sourcedFailures p (referenceRun w.bank (w.env.offer id q l err)).2.1 := by
  simp only [Env.offer, pure, bind, Script.bind]
  rw [referenceRun]
  rcases offer_cases (w.bank q.channel) q.request id with refuse | ⟨_, ok⟩
  · rw [refuse]
    exact refusal_failures _ _ _ old
  rw [ok]
  cases err with
  | none =>
      simp only [referenceRun, Env.enqueue, Env.updateCall]
      split <;> refine ⟨old.1, old.2.1, ?_⟩ <;>
        apply sourced_change _ _ old.2.2 <;>
        exact fun _ _ h => ⟨(fun _ e => nomatch e), h.2⟩
  | some c =>
      have failed : sourcedFailures p (w.env.updateCall id (fun r => { r with phase := .failed c })) := by
        refine ⟨old.1, old.2.1, ?_⟩
        apply sourced_change _ _ old.2.2
        exact fun r _ h => ⟨fun _ eq => (Phase.failed.inj eq) ▸ env r.channel, h.2⟩
      cases want : q.request.want with
      | false => exact failed
      | true =>
          simp [referenceRun, abort, Spec.step, put, Env.settle]
          refine ⟨old.1, old.2.1, ?_⟩
          apply sourced_change _ _ failed.2.2
          exact fun r _ h =>
            ⟨h.1, fun _ eq => (Outcome.failed.inj (Option.some.inj eq)) ▸ env r.channel⟩

theorem dispatch_failures (p : Causes) (w : Abstract) (id : Nat) (err : Option Nat)
    (old : sourcedFailures p w.env) (env : causes p w.env (.dispatch id err)) :
    sourcedFailures p (referenceRun w.bank (w.env.dispatch id err)).2.1 := by
  simp only [Env.dispatch, pure, bind, Script.bind]
  repeat' first | split | exact old | exact refusal_failures _ _ _ old | exact offer_failures _ _ _ _ _ _ old env

theorem abort_failures (p : Causes) (w : Abstract) (e : Env) (ch c : Nat) (peer : Bool)
    (old : sourcedFailures p e) (targets : SlotTargets (slots w.bank) e.calls)
    (why : ∀ id, p id ch c) :
    sourcedFailures p (referenceRun w.bank (abort e ch c peer)).2.1 := by
  cases q : (w.bank ch).queue <;> simp only [abort, referenceRun, Spec.step, q, Env.settle]
  · exact old
  all_goals
    refine ⟨old.1, old.2.1, ?_⟩
    apply sourced_change _ _ old.2.2
    intro r call h
    rename_i ticket
    have assigned := targets ch ticket.id (by simp [slots, q, owner])
    rw [call, Option.map_some] at assigned
    refine ⟨h.1, ?_⟩
    intro other eq
    rw [← Outcome.failed.inj (Option.some.inj eq), Option.some.inj assigned]
    exact why _

set_option maxHeartbeats 1200000

theorem failures_step (p : Causes) (w : Abstract) (ev : Event)
    (old : sourcedFailures p w.env) (targets : SlotTargets (slots w.bank) w.env.calls)
    (env : causes p w.env ev) :
    sourcedFailures p (abstractStep w ev).1.env := by
  change sourcedFailures p (referenceRun w.bank (schedule w.env ev)).2.1
  cases ev with
  | dispatch => exact dispatch_failures _ _ _ _ old env
  | remoteClose =>
      simp only [schedule, retire]
      repeat' first | split | exact old
      exact abort_failures _ _ _ _ _ _ old targets (env _ (by assumption))
  | retire =>
      simp only [schedule, retire]
      split
      · exact abort_failures _ _ _ _ _ _ old targets (fun id => old.2.1 _ (by assumption) id _)
      · exact old
  | _ =>
      simp only [schedule, Env.writer, Env.receipt, Env.finish, Env.updateCall,
        Env.failWrites, Env.incoming, Env.report, Env.enqueue, Env.violation, Env.close,
        Env.reply, Env.settle, pure, bind, Script.bind, referenceRun] <;>
        repeat' first
          | exact old
          | exact resume_failures _ _ _ old
          | simp only [referenceRun]
          | split
      all_goals
        first
          | refine ⟨old.1, old.2.1, ?_⟩
          | exact ⟨old.1, fun _ eq => (Option.some.inj eq) ▸ env, old.2.2⟩
          | exact ⟨fun _ eq => (Option.some.inj eq) ▸ env, old.2⟩
          | exact ⟨fun _ eq => (Option.some.inj eq) ▸ env,
              fun _ eq => (Option.some.inj eq) ▸ env, old.2.2⟩
      all_goals
        first
          | apply sourced_change _ _ old.2.2
            intro q _ h
            simp only [sourced] at h ⊢
            repeat' first | exact h | exact ⟨h.1, h.2⟩ | split
          | apply sourced_put _ _ old.2.2
            intro q h
            cases h
            simp [sourced]
      all_goals
        first
          | exact ⟨fun _ eq => (Phase.failed.inj eq) ▸ env _, h.2⟩
          | exact ⟨h.1, fun _ eq => nomatch eq⟩
          | exact ⟨(fun _ eq => nomatch eq), h.2⟩

def earlierFailure (events : Nat → Event) (i id ch c : Nat) : Prop :=
  ∃ j, j < i ∧ failureInput (openings events) j id ch c (events j)

theorem failure_history (events : Nat → Event) (i : Nat) :
    sourcedFailures (earlierFailure events i) (stateAt events i).env := by
  induction i with
  | zero => exact ⟨(fun _ h => nomatch h), (fun _ h => nomatch h), fun _ _ h => nomatch h⟩
  | succ i ih =>
      have later {id ch c} (source : earlierFailure events i id ch c) :
          earlierFailure events (i + 1) id ch c := by
        obtain ⟨j, before, env⟩ := source
        exact ⟨j, Nat.lt_succ_of_lt before, env⟩
      refine failures_step _ (stateAt events i) (events i) ?_ (slot_targets events i) ?_
      · exact ⟨fun c h id ch => later (ih.1 c h id ch), fun c h id ch => later (ih.2.1 c h id ch),
          fun id q h => ⟨fun c eq => later ((ih.2.2 id q h).1 c eq),
            fun c eq => later ((ih.2.2 id q h).2 c eq)⟩⟩
      generalize input : events i = ev
      cases ev <;> simp only [causes]
      case dispatch id err =>
        cases err
        · trivial
        · exact fun _ => ⟨i, Nat.lt_succ_self i, by rw [input]; exact ⟨rfl, rfl⟩⟩
      case remoteClose n c =>
        intro l found id
        have same : l.localId = n := by simpa using List.find?_some found
        have present : l.binding ∈ (stateAt events i).env.live.map Link.binding :=
          List.mem_map.mpr ⟨l, List.mem_of_find?_eq_some found, rfl⟩
        obtain ⟨h, hi, created⟩ := created_before events _ i present
        refine ⟨i, Nat.lt_succ_self i, ?_⟩
        rw [input]
        exact ⟨rfl, h, l.peer, l.session, hi, by simpa [Link.binding, same] using created⟩
      all_goals
        first
          | trivial
          | exact fun _ _ => ⟨i, Nat.lt_succ_self i, by rw [input]; rfl⟩
          | exact fun _ => ⟨i, Nat.lt_succ_self i, by rw [input]; exact ⟨rfl, rfl⟩⟩

end SSH
