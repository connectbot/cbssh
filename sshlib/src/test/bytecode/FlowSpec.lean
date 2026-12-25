/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  RFC 4254 §5.2. Mathematical integers. A release only returns credit when
  the threshold is met. TCP write progress is outside the window contract.
-/
import Semantics

namespace VM.Flow

structure Window where
  initial : Int
  threshold : Int
  available : Int
  held : Int
  remote : Int

def valid (s : Window) : Prop :=
  1 ≤ s.threshold ∧ s.threshold ≤ s.initial ∧ s.initial ≤ 2147483647 ∧
  0 ≤ s.available ∧ 0 ≤ s.held ∧ s.held < s.threshold ∧ s.available + s.held ≤ s.initial ∧
  0 ≤ s.remote ∧ s.remote ≤ 4294967295

inductive Input where
  | receive (n : Int)
  | release (n : Int)
  | adjust (n : Int)
  | send (n : Int)
  | chunk (remaining maximum : Int)
  | packet (n : Int)

def allowed (_ : Window) : Input → Prop
  | .adjust n | .packet n => fits64 n
  | .chunk n m => fits32 n ∧ fits32 m
  | .receive n | .release n | .send n => fits32 n

def spec (s : Window) : Input → Outcome
  | .receive n =>
    if 0 ≤ n ∧ n ≤ s.available then finished [.put .localRemaining (.l (s.available - n))]
    else rejected
  | .release n =>
    if 0 < n ∧ s.available + s.held + n ≤ s.initial then
      let total := s.held + n
      let add := Effect.put .releasedLocal (.i total)
      if total < s.threshold then returned (.i 0) [add]
      else returned (.i total) [add, .put .releasedLocal (.i 0), .put .localRemaining (.l (s.available + total))]
    else rejected
  | .adjust n =>
    if 0 < n ∧ s.remote + n ≤ 4294967295 then finished [.put .remoteRemaining (.l (s.remote + n))]
    else rejected
  | .send n =>
    if 0 ≤ n ∧ n ≤ s.remote then finished [.put .remoteRemaining (.l (s.remote - n))]
    else rejected
  | .chunk n m => returned (.i (min n (min s.remote m)))
  | .packet n =>
    if 1 ≤ n ∧ n ≤ 4294967295 then returned (.integer (some (min n 32768)))
    else returned .nil

def write (s : Window) : Effect → Window
  | .put .localRemaining (.l n) => { s with available := n }
  | .put .releasedLocal (.i n) => { s with held := n }
  | .put .remoteRemaining (.l n) => { s with remote := n }
  | _ => s

def advance (s : Window) (_ : Input) (o : Outcome) := o.effects.foldl write s

theorem preserves (s : Window) (i : Input) (h : valid s) (_ : allowed s i) :
    valid (advance s i (spec s i)) := by
  unfold valid at *
  cases i <;> simp only [spec] <;> (repeat' split) <;>
    simp only [advance, finished, returned, rejected, List.foldl, write] <;> bounds

/-- Credit the user has consumed but not yet released. -/
def outstanding (s : Window) := s.initial - s.available - s.held

def consumed : Input → Exit → Int
  | .receive n, .done => n
  | .release n, .returns _ => -n
  | _, _ => 0

theorem conservation (s : Window) (i : Input) :
    let o := spec s i
    let next := advance s i o
    outstanding next = outstanding s + consumed i o.exit := by
  cases i <;> simp only [spec] <;> (repeat' split) <;>
    simp only [advance, outstanding, consumed, finished, returned, rejected, List.foldl, write] <;> bounds

end VM.Flow
