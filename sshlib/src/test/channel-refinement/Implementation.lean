/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  The production request path resolves an immutable remote number, then
  runs the JVM identity and lifecycle guard before touching a reply slot.
  The reference looks up a generation directly. Prove these paths equivalent
  even when a different channel now has the same remote number.
-/
import Routing

namespace SSH
open Jvm

def lookupTarget (e : Env) (ch : Nat) (lookup : Nat → Option Link := e.byPeerNumber) :
    Option (Option Link) := do
  let some l := lookup ch | return none
  if !l.session then return none
  let result ← currentSession compiled (ch == l.generation)
    (!e.closeRequested ch) (!e.closeRequested l.generation)
  match result.value, result.calls with
  | some (.bit permitted), [] => return if permitted then some l else none
  | _, _ => none

theorem missing_target (e : Env) (ch : Nat) (gone : e.byHandle ch = none) :
    lookupTarget e ch = some none := by
  cases replacement : e.byPeerNumber ch with
  | none => simp [lookupTarget, replacement]
  | some l =>
      have different := retired_session e ch l gone replacement
      cases h : l.session <;> simp [lookupTarget, replacement, session_guard, h, different]

theorem live_target (e : Env) (ok : e.consistent) (ch : Nat) (l : Link)
    (found : e.byHandle ch = some l) :
    lookupTarget e ch = some (if !l.session || e.closeRequested ch then none else some l) := by
  have registered := registered_session e ok ch l found
  have gen : l.generation = ch := by simpa using List.find?_some found
  cases kind : l.session <;> cases closed : e.closeRequested ch <;>
    simp [lookupTarget, registered, kind, gen, closed, session_guard]

def routedDispatch (e : Env) (id : Nat) (error : Option Nat)
    (lookup : Nat → Option Link := e.byPeerNumber) : Option (Script Tick) := do
  let some q := e.calls id | return .done (e, [])
  if q.phase != .selected || e.disconnected.isSome then return .done (e, [])
  let some l ← lookupTarget e q.channel lookup |
    return .done (e.updateCall id (fun c => { c with phase := .refused }), [])
  -- The reply slot belongs to the registry entry. The packet address is
  -- taken from the API object, independently of the registry.
  return e.offer id { q with channel := l.generation } { l with peer := e.peerNumber q.channel } error

theorem dispatch_refines (e : Env) (ok : e.consistent) (id : Nat) (error : Option Nat) :
    routedDispatch e id error = some (e.dispatch id error) := by
  cases call : e.calls id with
  | none => simp [routedDispatch, Env.dispatch, call, pure]
  | some q =>
      by_cases disabled : (q.phase != .selected || e.disconnected.isSome) = true
      · simp [routedDispatch, Env.dispatch, call, disabled, pure]
      cases found : e.byHandle q.channel with
      | none =>
          simp [routedDispatch, Env.dispatch, call, disabled, found, missing_target e _ found,
            pure, bind, Script.bind]
      | some l =>
          have generation : l.generation = q.channel := by simpa using List.find?_some found
          have peer : e.peerNumber l.generation = l.peer :=
            (ok l.binding (List.mem_map.mpr ⟨l, List.mem_of_find?_eq_some found, rfl⟩)).2.1
          rw [generation] at peer
          have target := live_target e ok _ _ found
          cases kind : l.session <;> cases closed : e.closeRequested q.channel <;>
            simp [routedDispatch, Env.dispatch, call, disabled, target, found, kind, closed,
              peer, generation, pure, bind, Script.bind]
          have original : { l with generation := q.channel, session := true } = l := by
            rw [← generation, ← kind]
          exact congrArg (fun live => e.offer id q live error) original

def routedScript (e : Env) : Event → Option (Script Tick)
  | .dispatch id err => routedDispatch e id err
  | ev => some (schedule e ev)

def routedStep (w : Concrete) (ev : Event) : Option (Concrete × List Observation) := do
  let script ← routedScript w.env ev
  let (bank, env, out) ← implementationRun w.bank script
  return (⟨bank, env⟩, out)

theorem routed_step (w : Concrete) (ev : Event) (ok : w.env.consistent) :
    routedStep w ev = concreteStep w ev := by
  have same : routedScript w.env ev = some (schedule w.env ev) := by
    cases ev <;> first | rfl | exact dispatch_refines w.env ok _ _
  rw [routedStep, same]
  rfl

def routedRun (w : Concrete) : List Event → Option (Concrete × List (List Observation))
  | [] => some (w, [])
  | ev :: rest => do
      let (next, seen) ← routedStep w ev
      let (last, trace) ← routedRun next rest
      return (last, seen :: trace)

theorem finite_execution (events : List Event) :
    routedRun (image initial) events =
      some (image (abstractRun initial events).1, (abstractRun initial events).2) := by
  suffices same : ∀ w : Abstract, w.env.consistent →
      routedRun (image w) events = concreteRun (image w) events by
    rw [same initial initial_consistent, finite_refinement]
  induction events with
  | nil => intro _ _; rfl
  | cons ev rest ih =>
      intro w ok
      rw [routedRun, concreteRun, routed_step (image w) ev ok, step_refines]
      simp only [bind, Option.bind, ih _ (consistent_step w ev ok)]

theorem every_schedule (events : Nat → Event) :
    ∃ actual : Nat → Concrete, actual 0 = image initial ∧
      ∀ i, routedStep (actual i) (events i) =
        some (actual (i + 1), (abstractStep (stateAt events i) (events i)).2) := by
  refine ⟨fun i => image (stateAt events i), rfl, ?_⟩
  intro i
  rw [routed_step _ _ (registry_consistent events i)]
  exact step_refines _ _

theorem routed_execution (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, routedStep (actual i) (events i) = some (actual (i + 1), seen i)) :
    ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i) := by
  have linked (i : Nat) : actual i = image (stateAt events i) := by
    induction i with
    | zero => exact start
    | succ i ih =>
        have step := runs i
        rw [ih, routed_step _ _ (registry_consistent events i), step_refines] at step
        exact (congrArg Prod.fst (Option.some.inj step)).symm
  intro i
  have ok : (actual i).env.consistent := by
    rw [linked]
    exact registry_consistent events i
  rw [← routed_step _ _ ok]
  exact runs i

end SSH
