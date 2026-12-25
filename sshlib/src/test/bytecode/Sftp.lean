/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import Compiled
import SftpSpec

namespace VM.Sftp

set_option maxRecDepth 8192
set_option maxHeartbeats 1200000

def heap (n : Int) : Heap := [(.allocatedRequests, .l n)]

theorem exhausted (n : Int) : invoke Compiled.exhausted (heap n) [.self] =
    if test .lt (compareInt n 4294967296) 0 then some (boolResult false)
    else some (boolResult true) := by rfl

theorem allocate (n : Int) : invoke Compiled.allocate (heap n) [.self] =
    some (returned (.l (int64 (n + 1))) [.put .allocatedRequests (.l (int64 (n + 1)))]) := by rfl

theorem getId (x : Int) : invoke Compiled.getId [(.serial, .l x)] [.self] =
    some (returned (.i (int32 x))) := by rfl

theorem requestKind (x y : Option Nat) :
    invoke Compiled.accepts [(.kind, ref x)] [.self, ref y] = some (boolResult (accepts x y)) := by
  cases x with
  | none => rfl
  | some a =>
    cases y with
    | none => rfl
    | some b =>
      have raw : invoke Compiled.accepts [(.kind, .obj a)] [.self, .obj b] =
          if (decide (a = b)) == false then some (boolResult false) else some (boolResult true) := by rfl
      simp only [ref, raw]
      by_cases h : a = b <;> simp [accepts, h]

theorem signed (x : Int) (h : 1 ≤ x ∧ x ≤ limit) : int32 x = wire x := by
  unfold limit at h
  unfold int32 wire limit
  split <;> bounds

/-- Driver contract: the write mutex serializes this test and the accepted
    admission callback. No allocator is called after a refusal. -/
def step (s : Cursor) : Input → Option Outcome
  | .checkKind x y => invoke Compiled.accepts [(.kind, ref x)] [.self, ref y]
  | .admit => do
    match ← invoke Compiled.exhausted (heap s.spent) [.self] with
    | ⟨.returns (.i 1), []⟩ => some (returned .nil)
    | ⟨.returns (.i 0), []⟩ =>
      let ⟨.returns (.l serial), writes⟩ ← invoke Compiled.allocate (heap s.spent) [.self] | none
      let ⟨answer, []⟩ ← invoke Compiled.getId [(.serial, .l serial)] [.self] | none
      some ⟨answer, writes⟩
    | _ => none

theorem exactStep (s : Cursor) (i : Input) (h : valid s) (_ : allowed s i) :
    step s i = some (spec s i) := by
  cases i with
  | checkKind x y => exact requestKind x y
  | admit =>
    unfold valid limit at h
    simp only [step, spec, exhausted, cmp_lt, limit]
    split
    · simp only [boolResult, returned, bit, Bool.false_eq_true, ↓reduceIte, Option.bind_eq_bind,
                 Option.bind_some, allocate, getId]
      rw [widen (s.spent + 1) (by unfold fits64; bounds), signed (s.spent + 1) (by unfold limit; bounds)]
    · rfl

theorem histories {s xs last} (ok : valid s) :
    History step advance allowed s xs last ↔
    History (fun a i => some (spec a i)) advance allowed s xs last :=
  sameHistories exactStep preserves ok

theorem noReuse {xs last} (h : History step advance allowed ⟨0, []⟩ xs last) :
    last.issued.Nodup :=
  (simulate exactStep preserves (by simp [valid, limit]) h).2.2.2.1

/-- Count opportunities that reach the serial check, including refusals
    once the whole wire space has been spent. Reply checks do not spend an ID. -/
def attempts : List (Input × Outcome) → Nat
  | [] => 0
  | (.admit, _) :: xs => attempts xs + 1
  | (.checkKind _ _, _) :: xs => attempts xs

theorem counted {s xs last} (ok : valid s) (size : (s.issued.length : Int) = s.spent)
    (h : History (fun a i => some (spec a i)) advance allowed s xs last) :
    (last.issued.length : Int) = last.spent ∧ last.spent = min limit (s.spent + attempts xs) := by
  induction h with
  | nil =>
    have le := ok.2.1
    refine ⟨size, ?_⟩
    simp only [attempts]
    omega
  | @cons s i o rest last enabled observed _ ih =>
    cases observed
    have keep := preserves s i ok enabled
    have count : ((advance s i (spec s i)).issued.length : Int) = (advance s i (spec s i)).spent := by
      cases i with
      | checkKind => exact size
      | admit =>
        simp only [spec]
        split <;> simp [advance, returned, size]
    obtain ⟨length, spent⟩ := ih keep count
    refine ⟨length, ?_⟩
    cases i with
    | checkKind => exact spent
    | admit =>
      have le := ok.2.1
      simp only [attempts]
      simp only [spec] at spent
      split at spent <;> simp only [advance, returned] at spent <;> omega

/-- Starting empty, arbitrarily many admissions use exactly the available
    prefix, with no skipped, repeated or wrapped allocation. -/
theorem exactBudget {xs last} (h : History step advance allowed ⟨0, []⟩ xs last) :
    last.issued.Nodup ∧ (last.issued.length : Int) = min limit (attempts xs : Int) ∧
      last.spent = min limit (attempts xs : Int) := by
  have zero : valid ⟨0, []⟩ := by simp [valid, limit]
  obtain ⟨size, spent⟩ := counted zero rfl ((histories zero).mp h)
  simp only [Int.zero_add] at spent
  exact ⟨noReuse h, size.trans spent, spent⟩

theorem finalId (ids : List Int) (h : valid ⟨limit - 1, ids⟩) :
    step ⟨limit - 1, ids⟩ .admit =
      some (returned (.i 0) [.put .allocatedRequests (.l limit)]) := by
  rw [exactStep _ _ h trivial]
  rfl

theorem refuses (ids : List Int) (h : valid ⟨limit, ids⟩) :
    step ⟨limit, ids⟩ .admit = some (returned .nil) := by
  rw [exactStep _ _ h trivial]
  rfl

end VM.Sftp
