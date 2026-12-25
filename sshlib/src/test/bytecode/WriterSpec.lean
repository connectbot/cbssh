/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Admission during exchange, batch limits, and cancellation checkpoints.
  A gate is acquired per exchange. Release consumes exactly one hold.
-/
import Semantics

namespace VM.Writer

def control (t : Int) := (1 ≤ t ∧ t ≤ 4) ∨ (7 ≤ t ∧ t ≤ 49)
def valid (d : Int) := 0 ≤ d ∧ d ≤ 2147483647
def fail : Outcome := ⟨.raises .state, []⟩

inductive Input where
  | beginKex | releaseGate
  | select (type : Int)
  | startBatch (type : Int)
  | appendBatch (count type bytes next : Int)
  | selectable (caller : Option Bool) (ready : Bool)
  | checkpoint (caller : Option Bool)

def allowed (d : Int) : Input → Prop
  | .appendBatch count _ bytes next =>
    d = 0 ∧ 1 ≤ count ∧ count ≤ 8 ∧ 0 ≤ bytes ∧ bytes ≤ 2147483647 ∧ 0 ≤ next ∧ next ≤ 2147483647
  | _ => True

def checkReady (caller : Option Bool) (ready : Bool) : Outcome :=
  let ask := Effect.call .invokeReady [.thunk ready]
  match caller with
  | none => boolResult ready [ask]
  | some false => boolResult true [.call .isActive [.job false]]
  | some true => boolResult ready [.call .isActive [.job true], ask]

def checkpoint : Option Bool → Outcome
  | none => finished
  | some active => ⟨if active then .done else .raises .cancelled, [.call .ensureActive [.job active]]⟩

def spec (d : Int) : Input → Outcome
  | .beginKex =>
    if d < 2147483647 then finished [.put .keyExchanges (.i (d + 1))] else fail
  | .releaseGate =>
    if 0 < d then finished [.put .keyExchanges (.i (d - 1))] else fail
  | .select t => boolResult (decide (d = 0 ∨ (1 ≤ t ∧ t ≤ 4) ∨ (7 ≤ t ∧ t ≤ 49)))
  | .startBatch t => boolResult (decide (d = 0 ∧ t = 94))
  | .appendBatch count t bytes next =>
    boolResult (decide (count + 1 ≤ 8 ∧ t = 94 ∧ bytes + next ≤ 262144))
  | .selectable caller ready => checkReady caller ready
  | .checkpoint caller => checkpoint caller

def advance (d : Int) (_ : Input) (o : Outcome) : Int :=
  match o.effects with
  | [.put .keyExchanges (.i x)] => x
  | _ => d

theorem preserves (d : Int) (i : Input) (h : valid d) (_ : allowed d i) :
    valid (advance d i (spec d i)) := by
  unfold valid at *
  cases i with
  | beginKex | releaseGate =>
    simp only [spec]
    split <;> simp only [advance, finished, fail] <;> bounds
  | selectable caller ready =>
    cases caller with
    | none => exact h
    | some b => cases b <;> exact h
  | checkpoint caller => cases caller <;> exact h
  | _ => exact h

end VM.Writer
