/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import Compiled
import GlobalSpec

namespace VM.Global

set_option maxRecDepth 8192
set_option maxHeartbeats 1400000

def heap (q : Queue) : Heap :=
  [(.pending, .queue q.pending), (.selected, .i q.selected), (.received, .i q.arrived)]

theorem getHasCapacity (q : Queue) : invoke Compiled.getHasCapacity (heap q) [.self] =
    if test .ge q.pending.length 128 then some refused else some accepted := by rfl

theorem getHasReply (q : Queue) : invoke Compiled.getHasReply (heap q) [.self] =
    if test .le q.arrived 0 then some refused else some accepted := by rfl

theorem writing (q : Queue) (id : Nat) :
    invoke Compiled.writing (heap q) [.self, .obj id] =
    if test .ge q.selected q.pending.length then some refused
    else if q.selected < 0 then none
    else (do
      let x ← q.pending[q.selected.toNat]?
      if decide (x = id) == true then
        some (boolResult true [.put .selected (.i (int32 (q.selected + 1)))])
      else some refused) := by rfl

theorem receiveReply (q : Queue) : invoke Compiled.receiveReply (heap q) [.self] =
    if test .lt q.arrived q.selected then
      some (boolResult true [.put .received (.i (int32 (q.arrived + 1)))])
    else some refused := by rfl

theorem settle (x : Nat) (xs : List Nat) (a b : Int) (closed : Bool) (payload : Option Nat) :
    invoke Compiled.settle (heap ⟨x :: xs, a, b, closed⟩) [.self, ref payload] =
    some (returned (.obj x) [.put .received (.i (int32 (b + -1))),
        .put .selected (.i (int32 (a + -1))), .call .removeFirst [.obj x],
        .call .complete [.obj x, ref payload]]) := by
  cases payload <;> rfl

def step (q : Queue) : Input → Option Outcome
  | .register _ => invoke Compiled.getHasCapacity (heap q) [.self]
  | .select id => invoke Compiled.writing (heap q) [.self, .obj id]
  | .claim => invoke Compiled.receiveReply (heap q) [.self]
  | .answer payload => do
    match ← invoke Compiled.getHasReply (heap q) [.self] with
    | ⟨.returns (.i 0), []⟩ => some refused
    | ⟨.returns (.i 1), []⟩ => invoke Compiled.settle (heap q) [.self, ref payload]
    | _ => none
  | .cancel _ | .receipt | .close => some finished

theorem exactStep (q : Queue) (i : Input) (h : valid q) (_ : allowed q i) :
    step q i = some (spec q i) := by
  unfold valid at h
  cases i with
  | register =>
    simp only [step, spec, getHasCapacity, test, decide_eq_true_eq]
    repeat' first | rfl | (exfalso; bounds) | split
  | select id =>
    simp only [step, spec, writing, test, decide_eq_true_eq]
    split
    · rw [List.getElem?_eq_none (by bounds)]
      rfl
    · have bound : q.selected.toNat < q.pending.length := by bounds
      rw [if_neg (by intro; bounds), List.getElem?_eq_getElem bound,
          narrow (q.selected + 1) (by unfold fits32; bounds)]
      simp
      split <;> rfl
  | claim =>
    simp only [step, spec, receiveReply, test, decide_eq_true_eq]
    rw [narrow (q.arrived + 1) (by unfold fits32; bounds)]
    split <;> rfl
  | answer payload =>
    rcases q with ⟨xs, a, b, c⟩
    cases xs with
    | nil =>
      simp only [List.length_nil] at h
      simp only [step, spec, getHasReply, test, decide_eq_true_eq, if_pos (show b ≤ 0 by bounds)]
      rfl
    | cons x xs =>
      simp only [List.length_cons] at h
      simp only [step, spec, getHasReply, test, decide_eq_true_eq, settle]
      rw [narrow (b + -1) (by unfold fits32; bounds), narrow (a + -1) (by unfold fits32; bounds)]
      split
      · rw [if_neg (by intro; bounds)]
        rfl
      · rw [if_pos (by bounds)]
        rfl
  | cancel | receipt | close => rfl

theorem histories {xs last} :
    History step advance allowed initial xs last ↔
    History (fun a i => some (spec a i)) advance allowed initial xs last :=
  sameHistories exactStep preserves (by simp [valid, initial])

/-- Even a failed reply (null payload) consumes the same claimed head. -/
theorem onlyHead (q : Queue) (payload : Option Nat) (x : Nat) (effects : List Effect)
    (ok : valid q) (openQ : allowed q (.answer payload))
    (h : step q (.answer payload) = some (returned (.obj x) effects)) :
    q.pending.head? = some x ∧ 0 < q.arrived ∧ q.arrived ≤ q.selected := by
  rw [exactStep _ _ ok openQ] at h
  have le := ok.2.1
  cases eq : q.pending <;> simp only [spec, eq] at h
  · cases h
  · split at h
    · cases h
      exact ⟨rfl, by bounds, le⟩
    · cases h

/-- Replies are exactly a prefix of admitted slots in FIFO order. The
    suffix is still outstanding unless teardown has failed those slots. -/
theorem fifo {xs last} (h : History step advance allowed initial xs last) :
    ∃ remaining, xs.flatMap registered = xs.flatMap answered ++ remaining ∧
      (last.closed = false → remaining = last.pending) := by
  simpa only [initial, List.nil_append] using queueTrace (histories.mp h)

end VM.Global
