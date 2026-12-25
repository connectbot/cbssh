/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import Bytecode

namespace VM

def returned (x : Word) (log : List Effect := []) : Outcome := ⟨.returns x, log⟩
def finished (log : List Effect := []) : Outcome := ⟨.done, log⟩
def rejected : Outcome := ⟨.raises .ssh, []⟩
def boolResult (p : Bool) (log : List Effect := []) : Outcome := returned (bit p) log

-- Split conjunctions constructively before calling the arithmetic tactic.
-- Leaving this to the tactic can introduce classical propositional decisions.
macro "bounds" : tactic => `(tactic| (repeat' apply And.intro) <;> omega)

def fits32 (x : Int) := -2147483648 ≤ x ∧ x ≤ 2147483647
def fits64 (x : Int) := -9223372036854775808 ≤ x ∧ x ≤ 9223372036854775807

theorem narrow (x : Int) (h : fits32 x) : int32 x = x := by
  unfold fits32 at h
  unfold int32
  omega

theorem widen (x : Int) (h : fits64 x) : int64 x = x := by
  unfold fits64 at h
  unfold int64
  omega

@[simp] theorem cmp_le (x y : Int) : test .le (compareInt x y) 0 = true ↔ x ≤ y := by
  simp only [test, decide_eq_true_eq, compareInt]
  split <;> (try split) <;> constructor <;> intro <;> omega

@[simp] theorem cmp_gt (x y : Int) : test .gt (compareInt x y) 0 = true ↔ x > y := by
  simp only [test, decide_eq_true_eq, compareInt]
  split <;> (try split) <;> constructor <;> intro <;> omega

@[simp] theorem cmp_lt (x y : Int) : test .lt (compareInt x y) 0 = true ↔ x < y := by
  simp only [test, decide_eq_true_eq, compareInt]
  split <;> (try split) <;> constructor <;> intro <;> omega

/-- A history records the pre-state, input and exact observable outcome of each
    operation. The caller may choose its next input after seeing the outcome. -/
inductive History {S I : Type} (step : S → I → Option Outcome)
    (advance : S → I → Outcome → S) (allowed : S → I → Prop) :
    S → List (I × Outcome) → S → Prop where
  | nil (s) : History step advance allowed s [] s
  | cons {s i o rest last} : allowed s i → step s i = some o →
      History step advance allowed (advance s i o) rest last →
      History step advance allowed s ((i, o) :: rest) last

/-- Forward simulation for arbitrary finite histories, hence each observable
    finite prefix of an infinite run. Makes no fairness or termination claim. -/
theorem simulate {S I : Type} {step : S → I → Option Outcome} {spec : S → I → Outcome}
    {advance : S → I → Outcome → S} {allowed : S → I → Prop} {good : S → Prop}
    (exactStep : ∀ s i, good s → allowed s i → step s i = some (spec s i))
    (preserves : ∀ s i, good s → allowed s i → good (advance s i (spec s i)))
    {s xs last} (ok : good s) (h : History step advance allowed s xs last) :
    History (fun a i => some (spec a i)) advance allowed s xs last ∧ good last := by
  induction h with
  | nil => exact ⟨.nil _, ok⟩
  | @cons s i o rest last enabled observed _ ih =>
      rw [exactStep s i ok enabled] at observed
      cases observed
      obtain ⟨trace, valid⟩ := ih (preserves s i ok enabled)
      exact ⟨.cons enabled rfl trace, valid⟩

/-- Every allowed reference history also runs on the interpreted methods.
    The converse direction rules out a missing transition, including when
    the next input depends on an earlier observable outcome. -/
theorem sameHistories {S I : Type} {step : S → I → Option Outcome} {spec : S → I → Outcome}
    {advance : S → I → Outcome → S} {allowed : S → I → Prop} {good : S → Prop}
    (exactStep : ∀ s i, good s → allowed s i → step s i = some (spec s i))
    (preserves : ∀ s i, good s → allowed s i → good (advance s i (spec s i)))
    {s xs last} (ok : good s) :
    History step advance allowed s xs last ↔
      History (fun a i => some (spec a i)) advance allowed s xs last := by
  constructor
  · exact fun h => (simulate exactStep preserves ok h).1
  · intro h
    induction h with
    | nil => exact .nil _
    | @cons s i o rest last enabled observed _ ih =>
      cases observed
      exact .cons enabled (exactStep s i ok enabled) (ih (preserves s i ok enabled))

end VM
