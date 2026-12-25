/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import Returns

namespace SSH

/-- A success can only belong to an admitted invocation with its own
    receipt and, for want_reply, a successful decision on its own promise. -/
def entitled (e : Env) (id : Nat) : Prop :=
  ∃ q, e.calls id = some q ∧ q.phase = .admitted ∧ q.written = true ∧
    (q.request.want = true → q.decision = some (.returned true))

abbrev Projection := Bank (Option Outcome) × List (Nat × Outcome)

/-- A source for every public outcome. Failed submission and failed writing
    are distinct from a negative SSH reply. The protocol can also settle a
    promise exceptionally when its channel is retired. -/
inductive Allowed (e : Env) (id : Nat) : Event → Outcome → Prop
  | cancel : Allowed e id (.cancel id) .cancelled
  | refused (q) (call : e.calls id = some q) (localRefusal : q.phase = .refused) :
      Allowed e id (.resume id) (.returned false)
  | error (q cause) (call : e.calls id = some q) (rejected : q.phase = .failed cause) :
      Allowed e id (.resume id) (.failed cause)
  | disconnected (q cause) (call : e.calls id = some q)
      (waiting : q.phase = .submitted ∨ q.phase = .selected) (stop : e.disconnected = some cause) :
      Allowed e id (.resume id) (.failed cause)
  | lost (q cause) (call : e.calls id = some q) (admitted : q.phase = .admitted)
      (pending : q.written = false) (failed : e.writerFailure = some cause) :
      Allowed e id (.resume id) (.failed cause)
  | sent (q) (call : e.calls id = some q) (admitted : q.phase = .admitted)
      (receipt : q.written = true) (silent : q.request.want = false) :
      Allowed e id (.resume id) (.returned true)
  | decided (q out) (call : e.calls id = some q) (admitted : q.phase = .admitted)
      (receipt : q.written = true) (wanted : q.request.want = true)
      (settled : q.decision = some out) : Allowed e id (.resume id) out

/-- Each step is silent or publishes one fresh result and records it. -/
def permits (e : Env) (ev : Event) (v : Projection) : Prop :=
  match v.2 with
  | [] => v.1 = e.results
  | [(n, out)] =>
      e.results n = none ∧ v.1 = put e.results n (some out) ∧
      Allowed e n ev out
  | _ => False

theorem finish_permitted (e : Env) (id : Nat) (out : Outcome) {ev : Event}
    (allowed : Allowed e id ev out) :
    permits e ev (view (e.finish id out)) := by
  cases h : e.calls id <;> cases r : e.results id <;>
    simp [Env.finish, h, r, permits, view, results]
  exact allowed

theorem resume_permitted (e : Env) (id : Nat) :
    permits e (.resume id) (view (e.resume id)) := by
  cases found : e.calls id with
  | none => simp [Env.resume, found, view, permits, results]
  | some q =>
      cases ph : q.phase with
      | submitted | selected =>
          cases h : e.disconnected <;> simp [Env.resume, found, ph, h]
          · rfl
          · exact finish_permitted _ _ _ (.disconnected q _ found (by simp [ph]) h)
      | refused =>
          simp [Env.resume, found, ph]
          exact finish_permitted _ _ _ (.refused q found ph)
      | failed =>
          simp [Env.resume, found, ph]
          exact finish_permitted _ _ _ (.error q _ found ph)
      | admitted =>
          cases wrote : q.written with
          | false =>
              cases h : e.writerFailure <;> simp [Env.resume, found, ph, wrote, h]
              · rfl
              · exact finish_permitted _ _ _ (.lost q _ found ph wrote h)
          | true =>
              cases want : q.request.want with
              | false =>
                  simp [Env.resume, found, ph, wrote, want]
                  exact finish_permitted _ _ _ (.sent q found ph wrote want)
              | true =>
                  cases h : q.decision <;> simp [Env.resume, found, ph, wrote, want, h]
                  · rfl
                  · exact finish_permitted _ _ _ (.decided q _ found ph wrote want h)

def projection (pair : Abstract × List Observation) : Projection :=
  view (pair.1.env, pair.2)

theorem published (w : Abstract) (event : Event) :
    permits w.env event (projection (abstractStep w event)) := by
  change permits _ _ (view (referenceRun w.bank (schedule w.env event)).2)
  rw [return_boundary]
  cases event <;> first
    | rfl
    | exact resume_permitted _ _
    | exact finish_permitted _ _ _ .cancel

def count (id : Nat) (deliveries : List (Nat × α)) : Nat :=
  (deliveries.filter (fun pair => pair.1 == id)).length

theorem permitted (e : Env) (p : Projection) {ev : Event} (rule : permits e ev p)
    (id : Nat) (result : Outcome) (member : (id, result) ∈ p.2) : Allowed e id ev result := by
  rcases p with ⟨after, _ | ⟨⟨n, out⟩, _ | ⟨_, _⟩⟩⟩
  · simp at member
  · simp at member
    rcases member with ⟨rfl, rfl⟩
    exact rule.2.2
  · exact False.elim rule

theorem allowed_result (w : Abstract) (event : Event) (after : Concrete)
    (seen : List Observation) (id : Nat) (out : Outcome)
    (run : concreteStep (image w) event = some (after, seen))
    (sent : .result id out ∈ seen) : Allowed w.env id event out := by
  rw [step_refines] at run
  have outputs : (abstractStep w event).2 = seen := congrArg Prod.snd (Option.some.inj run)
  rw [← outputs] at sent
  apply permitted _ _ (published w event)
  exact List.mem_filterMap.mpr ⟨_, sent, rfl⟩

theorem justified_success (w : Abstract) (event : Event) (after : Concrete)
    (seen : List Observation) (id : Nat)
    (run : concreteStep (image w) event = some (after, seen))
    (sent : .result id (.returned true) ∈ seen) : entitled w.env id := by
  cases allowed_result w event after seen id _ run sent with
  | sent q call phase receipt silent => exact ⟨q, call, phase, receipt, by simp [silent]⟩
  | decided q _ call phase receipt _ answer => exact ⟨q, call, phase, receipt, fun _ => answer⟩

theorem balance (e : Env) (p : Projection) {ev : Event} (rule : permits e ev p) (n : Nat) :
    (e.results n).toList.length + count n p.2 = (p.1 n).toList.length := by
  rcases p with ⟨after, _ | ⟨⟨id, out⟩, _ | ⟨_, _⟩⟩⟩
  · change after = e.results at rule
    rw [rule]
    rfl
  · change e.results id = none ∧ after = put e.results id (some out) ∧ _ at rule
    rw [rule.2.1]
    by_cases same : id = n
    · subst id
      simp [count, put, rule.1]
    · simp [count, put, same, Ne.symm same]
  · exact False.elim rule

theorem counted (w : Abstract) (events : List Event) (id : Nat) :
    (w.env.results id).toList.length + count id ((abstractRun w events).2.flatMap results) =
      ((abstractRun w events).1.env.results id).toList.length := by
  induction events generalizing w with
  | nil => rfl
  | cons event rest ih =>
      simp only [abstractRun, List.flatMap_cons, count, List.filter_append, List.length_append]
      rw [← Nat.add_assoc]
      have emitted := balance _ _ (published w event) id
      change (w.env.results id).toList.length + count id (results (abstractStep w event).2) =
        ((abstractStep w event).1.env.results id).toList.length at emitted
      unfold count at emitted
      rw [emitted]
      exact ih _

theorem at_most_once (events : List Event) (id : Nat) (after : Concrete)
    (trace : List (List Observation)) (runs : concreteRun (image initial) events = some (after, trace)) :
    count id (trace.flatMap results) ≤ 1 := by
  rw [finite_refinement] at runs
  have outputs := congrArg Prod.snd (Option.some.inj runs)
  have eq : (abstractRun initial events).2 = trace := outputs
  rw [← eq]
  have one := counted initial events id
  change 0 + _ = _ at one
  rw [Nat.zero_add] at one
  rw [one]
  cases (abstractRun initial events).1.env.results id <;> simp

end SSH
