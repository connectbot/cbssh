/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  The ghost list includes every ID spent in the session. In particular,
  retirement, timeout and cancellation cannot shorten this list.
-/
import Semantics

namespace VM.Sftp

def limit : Int := 4294967296

/-- Signed representation of a wire ID. The final serial maps to zero. -/
def wire (serial : Int) : Int := if serial < 2147483648 then serial else serial - limit

theorem distinct {x y : Int} (hx : 1 ≤ x ∧ x ≤ limit) (hy : 1 ≤ y ∧ y ≤ limit) :
    wire x = wire y ↔ x = y := by
  unfold wire limit at *
  split <;> split <;> constructor <;> intro <;> bounds

structure Cursor where
  spent : Int
  issued : List Int

def valid (c : Cursor) : Prop := 0 ≤ c.spent ∧ c.spent ≤ limit ∧ c.issued.Nodup ∧
  ∀ id ∈ c.issued, ∃ x, 1 ≤ x ∧ x ≤ c.spent ∧ id = wire x

inductive Input where
  | admit
  | checkKind (actual expected : Option Nat)

/-- The wire request must have a kind. Only the expected kind can be a wildcard. -/
def accepts (actual expected : Option Nat) : Bool :=
  actual.isSome && (expected.isNone || decide (actual = expected))

def spec (s : Cursor) : Input → Outcome
  | .admit =>
    if s.spent < limit then
      returned (.i (wire (s.spent + 1))) [.put .allocatedRequests (.l (s.spent + 1))]
    else returned .nil
  | .checkKind x y => boolResult (accepts x y)

def advance (s : Cursor) (i : Input) (o : Outcome) : Cursor :=
  match i, o with
  | .admit, ⟨.returns (.i id), [.put .allocatedRequests (.l n)]⟩ => ⟨n, id :: s.issued⟩
  | _, _ => s

def allowed (_ : Cursor) (_ : Input) := True

theorem preserves (s : Cursor) (i : Input) (h : valid s) (_ : allowed s i) :
    valid (advance s i (spec s i)) := by
  cases i with
  | checkKind => exact h
  | admit =>
    simp only [spec]
    split
    · obtain ⟨lo, hi, unique, prev⟩ := h
      simp only [advance, returned, valid, List.nodup_cons]
      refine ⟨by bounds, by bounds, ⟨?_, unique⟩, ?_⟩
      · intro seen
        obtain ⟨x, hx, bound, eq⟩ := prev _ seen
        have ne := (distinct (x := s.spent + 1) (y := x) (by bounds) (by bounds)).mp eq
        bounds
      · intro id member
        rcases List.mem_cons.mp member with eq | tail
        · exact ⟨s.spent + 1, by bounds, by bounds, eq⟩
        · obtain ⟨x, hx, bound, eq⟩ := prev id tail
          exact ⟨x, hx, by bounds, eq⟩
    · exact h

end VM.Sftp
