/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  RFC 4254 §4. The FIFO is partitioned into a replied-but-buffered prefix,
  further writer-selected slots and unselected registrations. A receipt
  imposes no additional ordering on the peer's response.
-/
import Semantics

namespace VM.Global

structure Queue where
  pending : List Nat
  selected : Int
  arrived : Int
  closed : Bool

def initial : Queue := ⟨[], 0, 0, false⟩
def valid (q : Queue) := 0 ≤ q.arrived ∧ q.arrived ≤ q.selected ∧
  q.selected ≤ q.pending.length ∧ q.pending.length ≤ 128 ∧ (q.closed → q.pending = [])

inductive Input where
  | register (id : Nat)
  | select (id : Nat)
  | claim
  | answer (payload : Option Nat)
  | cancel (id : Nat)
  | receipt
  | close

def allowed (q : Queue) (_ : Input) := q.closed = false

def accepted : Outcome := boolResult true
def refused : Outcome := boolResult false

def spec (q : Queue) : Input → Outcome
  | .register _ => if q.pending.length < 128 then accepted else refused
  | .select id =>
    if q.pending[q.selected.toNat]? = some id then
      boolResult true [.put .selected (.i (q.selected + 1))]
    else refused
  | .claim =>
    if q.arrived < q.selected then boolResult true [.put .received (.i (q.arrived + 1))]
    else refused
  | .answer payload =>
    match q.pending with
    | [] => refused
    | head :: _ =>
      if q.arrived > 0 then returned (.obj head) [
        .put .received (.i (q.arrived - 1)), .put .selected (.i (q.selected - 1)),
        .call .removeFirst [.obj head], .call .complete [.obj head, ref payload]]
      else refused
  | .cancel _ | .receipt | .close => finished

def write (q : Queue) : Effect → Queue
  | .put .received (.i x) => { q with arrived := x }
  | .put .selected (.i x) => { q with selected := x }
  | .call .removeFirst _ => { q with pending := q.pending.tail }
  | _ => q

/-- The caller appends on registration, leaves the slot on cancellation and
    clears all slots at shutdown. Only the guards and settlement below are
    bytecode judgments. Registration and disconnect callbacks are contracts. -/
def advance (q : Queue) (i : Input) (o : Outcome) : Queue :=
  match i, o.exit with
  | .register id, .returns (.i 1) => { q with pending := q.pending ++ [id] }
  | .close, _ => ⟨[], 0, 0, true⟩
  | _, _ => o.effects.foldl write q

theorem preserves (q : Queue) (i : Input) (h : valid q) (active : allowed q i) :
    valid (advance q i (spec q i)) := by
  unfold allowed at active
  unfold valid at *
  cases i with
  | register id =>
    simp only [spec]
    split
    · simp [accepted, boolResult, returned, bit, advance, active]; bounds
    · exact h
  | select id =>
    simp only [spec]
    split
    next selected =>
      have bound := List.getElem?_eq_some_iff.mp selected
      obtain ⟨index, _⟩ := bound
      simp [advance, boolResult, returned, write, active]
      bounds
    · exact h
  | claim =>
    simp only [spec]
    split
    · simp [advance, boolResult, returned, write, active]; bounds
    · exact h
  | answer payload =>
    cases eq : q.pending with
    | nil => simp only [spec, eq]; exact h
    | cons x xs =>
      simp only [spec, eq]
      split
      · simp only [eq, List.length_cons] at h
        simp [advance, returned, write, active, eq]
        bounds
      · exact h
  | close => simp [advance]
  | cancel | receipt => exact h

theorem cancelRetains (q : Queue) (id : Nat) :
    advance q (.cancel id) (spec q (.cancel id)) = q := by rfl

/-- Count successful admissions and actual completion callbacks independently
    of the counters used by the queue. A refusal is a reply with a null payload. -/
def registered (event : Input × Outcome) : List Nat :=
  match event.1, event.2.exit with
  | .register id, .returns (.i 1) => [id]
  | _, _ => []

def answered (event : Input × Outcome) : List Nat :=
  match event.2.effects with
  | [_, _, _, .call .complete [.obj id, _]] => [id]
  | _ => []

theorem queueStep (q : Queue) (i : Input) (running : i ≠ .close) :
    q.pending ++ registered (i, spec q i) =
      answered (i, spec q i) ++ (advance q i (spec q i)).pending := by
  cases i with
  | close => exact (running rfl).elim
  | register id =>
    simp only [spec]
    split
    · rfl
    · simp [registered, answered, advance, refused, boolResult, returned, bit]
  | select id | claim =>
    simp only [spec]
    split <;> simp [advance, write, boolResult, returned, registered, answered, refused]
  | answer payload =>
    cases eq : q.pending with
    | nil => simp [spec, eq, registered, answered, advance, refused, boolResult, returned]
    | cons x xs =>
      simp only [spec, eq]
      split <;> simp [eq, advance, write, registered, answered, returned, refused, boolResult]
  | cancel | receipt => simp [registered, answered, spec, advance, finished]

theorem queueTrace {q xs last}
    (h : History (fun a i => some (spec a i)) advance allowed q xs last) :
    ∃ remaining, q.pending ++ xs.flatMap registered = xs.flatMap answered ++ remaining ∧
      (last.closed = false → remaining = last.pending) := by
  induction h with
  | nil => exact ⟨_, by simp, fun _ => rfl⟩
  | @cons q i o rest last enabled observed tail ih =>
    cases observed
    have closing : i = .close ∨ i ≠ .close := by cases i <;> simp
    rcases closing with ends | ends
    · subst i
      cases tail with
      | nil => exact ⟨q.pending, by simp [registered, answered, spec, finished], by simp [advance]⟩
      | cons active _ _ => simp [allowed, advance] at active
    · obtain ⟨remaining, order, pending⟩ := ih
      refine ⟨remaining, ?_, pending⟩
      rw [List.flatMap_cons, List.flatMap_cons, ← List.append_assoc, queueStep _ _ ends,
          List.append_assoc, order, List.append_assoc]

end VM.Global
