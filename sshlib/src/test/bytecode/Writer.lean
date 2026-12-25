/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import Compiled
import WriterSpec

namespace VM.Writer
set_option maxRecDepth 8192
set_option maxHeartbeats 1200000

def job : Option Bool → Word
  | some active => .job active
  | none => .nil

def step (d : Int) : Input → Option Outcome
  | .beginKex => invoke Compiled.beginKex [(.keyExchanges, .i d)] [.self]
  | .releaseGate => invoke Compiled.releaseGate [(.keyExchanges, .i d)] [.self]
  | .select t => invoke Compiled.eligible [] [.i d, .i t]
  | .startBatch t => invoke Compiled.canStartBatch [] [.i d, .i t]
  | .appendBatch count t bytes next =>
    invoke Compiled.canAppendBatch [] [.i count, .i t, .i bytes, .i next]
  | .selectable caller ready =>
    invoke Compiled.selectable [(.caller, job caller), (.ready, .thunk ready)] [.self]
  | .checkpoint caller => invoke Compiled.checkCaller [(.caller, job caller)] [.self]

theorem eligible (d t : Int) : step d (.select t) =
    if test .eq d 0 then some (boolResult true)
    else
      let other := if test .gt 7 t then some (boolResult false)
        else if test .ge t 50 then some (boolResult false) else some (boolResult true)
      if test .gt 1 t then other
      else if test .ge t 5 then other else some (boolResult true) := by rfl

theorem canStartBatch (d t : Int) : step d (.startBatch t) =
    if test .ne d 0 then some (boolResult false)
    else if test .ne t 94 then some (boolResult false) else some (boolResult true) := by rfl

theorem canAppendBatch (d count t bytes next : Int) : step d (.appendBatch count t bytes next) =
    if test .ge count 8 then some (boolResult false)
    else if test .ne t 94 then some (boolResult false)
    else if test .gt next (int32 (262144 - bytes)) then some (boolResult false)
    else some (boolResult true) := by rfl

theorem beginKex (d : Int) : step d .beginKex =
    if test .lt d 2147483647 then some (finished [.put .keyExchanges (.i (int32 (d + 1)))])
    else some fail := by rfl

theorem releaseGate (d : Int) : step d .releaseGate =
    if test .gt d 0 then some (finished [.put .keyExchanges (.i (int32 (d + -1)))])
    else some fail := by rfl

theorem selectable (d : Int) (caller : Option Bool) (ready : Bool) :
    step d (.selectable caller ready) = some (checkReady caller ready) := by
  cases caller with
  | none => cases ready <;> rfl
  | some active => cases active <;> cases ready <;> rfl

theorem checkCaller (d : Int) (caller : Option Bool) :
    step d (.checkpoint caller) = some (checkpoint caller) := by
  cases caller with
  | none => rfl
  | some active => cases active <;> rfl

theorem exactStep (d : Int) (i : Input) (h : valid d) (allowedI : allowed d i) :
    step d i = some (spec d i) := by
  unfold valid at h
  cases i with
  | beginKex =>
    simp only [beginKex, spec, test, decide_eq_true_eq]
    split
    · rw [narrow _ (by unfold fits32; bounds)]
    · rfl
  | releaseGate =>
    simp only [releaseGate, spec, test, decide_eq_true_eq]
    split
    · rw [narrow _ (by unfold fits32; bounds)]
      try rfl
    · rfl
  | select t =>
    simp only [eligible, spec, test, decide_eq_true_eq]
    (repeat' split) <;> apply congrArg (fun b => some (boolResult b)) <;> symm
    all_goals first
      | apply decide_eq_false; intro; bounds
      | apply decide_eq_true; first | left; bounds | right; left; bounds | right; right; bounds
  | startBatch t =>
    simp only [canStartBatch, spec, test, decide_eq_true_eq]
    (repeat' split) <;> apply congrArg (fun b => some (boolResult b)) <;> symm
    all_goals try simp only [ne_eq, Decidable.not_not] at *
    all_goals first | apply decide_eq_true; bounds | apply decide_eq_false; intro; bounds
  | appendBatch count t bytes next =>
    simp only [allowed] at allowedI
    simp only [canAppendBatch, spec, test, decide_eq_true_eq]
    rw [narrow _ (by unfold fits32; bounds)]
    (repeat' split) <;> apply congrArg (fun b => some (boolResult b)) <;> symm
    all_goals try simp only [ne_eq, Decidable.not_not] at *
    all_goals first | apply decide_eq_true; bounds | apply decide_eq_false; intro; bounds
  | selectable c r => exact selectable d c r
  | checkpoint c => exact checkCaller d c

theorem histories {xs last} :
    History step advance allowed 0 xs last ↔
    History (fun a i => some (spec a i)) advance allowed 0 xs last :=
  sameHistories exactStep preserves (by unfold valid; decide)

theorem noOrdinaryDuringKex (d t : Int) (hold : 0 < d) (ordinary : ¬control t) :
    step d (.select t) = some (boolResult false) := by
  unfold control at ordinary
  simp only [Decidable.not_and_iff_or_not, not_or] at ordinary
  rw [eligible]
  simp only [test, decide_eq_true_eq]
  repeat' first | rfl | (exfalso; bounds) | split

end VM.Writer
