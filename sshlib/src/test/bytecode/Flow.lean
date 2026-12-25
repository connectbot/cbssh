/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import Compiled
import FlowSpec

namespace VM.Flow

set_option maxRecDepth 8192
set_option maxHeartbeats 1800000

def heap (s : Window) : Heap :=
  [(.initialSize, .i s.initial), (.adjustmentThreshold, .i s.threshold),
   (.localRemaining, .l s.available), (.releasedLocal, .i s.held), (.remoteRemaining, .l s.remote)]

def step (s : Window) : Input → Option Outcome
  | .receive n => invoke Compiled.consumeLocal (heap s) [.self, .i n]
  | .release n => invoke Compiled.releaseLocal (heap s) [.self, .i n]
  | .adjust n => invoke Compiled.adjustRemote (heap s) [.self, .l n]
  | .send n => invoke Compiled.consumeRemote (heap s) [.self, .i n]
  | .chunk n m => invoke Compiled.sendChunkSize (heap s) [.self, .i n, .i m]
  | .packet n => invoke Compiled.boundRemotePacketSize [] [.l n]

-- Definitional equalities retain actual machine arithmetic, branch order,
-- failure class and every intermediate store. No input bound is assumed here.
theorem consumeLocal (s : Window) (n : Int) : step s (.receive n) =
    if test .ge n 0 then
      if test .le (compareInt n s.available) 0 then
        some (finished [.put .localRemaining (.l (int64 (s.available - n)))])
      else some rejected
    else some rejected := by rfl

theorem releaseLocal (s : Window) (n : Int) : step s (.release n) =
    if test .gt n 0 then
      if test .le (compareInt (int64 (int64 (s.available + s.held) + n)) s.initial) 0 then
        let total := int32 (s.held + n)
        let add := Effect.put .releasedLocal (.i total)
        if test .ge total s.threshold then
          some (returned (.i total) [add, .put .releasedLocal (.i 0),
            .put .localRemaining (.l (int64 (s.available + total)))])
        else some (returned (.i 0) [add])
      else some rejected
    else some rejected := by rfl

theorem adjustRemote (s : Window) (n : Int) : step s (.adjust n) =
    if test .gt (compareInt n 0) 0 then
      if test .le (compareInt n (int64 (4294967295 - s.remote))) 0 then
        some (finished [.put .remoteRemaining (.l (int64 (s.remote + n)))])
      else some rejected
    else some rejected := by rfl

theorem consumeRemote (s : Window) (n : Int) : step s (.send n) =
    if test .lt n 0 then some rejected
    else if test .le (compareInt n s.remote) 0 then
      some (finished [.put .remoteRemaining (.l (int64 (s.remote - n)))])
    else some rejected := by rfl

theorem sendChunkSize (s : Window) (n m : Int) : step s (.chunk n m) =
    some (returned (.i (int32 (min n (min s.remote m))))) := by rfl

theorem boundRemotePacketSize (s : Window) (n : Int) : step s (.packet n) =
    if test .gt (compareInt n 0) 0 then
      if test .le (compareInt n 4294967295) 0 then
        some (returned (.integer (some (int32 (min n 32768)))))
      else some (returned .nil)
    else some (returned .nil) := by rfl

theorem exactStep (s : Window) (i : Input) (h : valid s) (a : allowed s i) :
    step s i = some (spec s i) := by
  unfold valid at h
  cases i <;> simp only [allowed, fits32, fits64] at a
  case receive n =>
    rw [consumeLocal, widen (s.available - n) (by unfold fits64; bounds)]
    simp only [spec, cmp_le]
    simp only [test, decide_eq_true_eq]
    repeat' first | rfl | (exfalso; (try simp only [Decidable.not_and_iff_or_not] at *); bounds) | split
  case release n =>
    rw [releaseLocal, widen (s.available + s.held) (by unfold fits64; bounds),
        widen (s.available + s.held + n) (by unfold fits64; bounds)]
    simp only [spec, cmp_le]
    simp only [test, decide_eq_true_eq]
    split
    · split
      · rw [narrow (s.held + n) (by unfold fits32; bounds),
            widen (s.available + (s.held + n)) (by unfold fits64; bounds)]
        repeat' first | rfl | (exfalso; (try simp only [Decidable.not_and_iff_or_not] at *); bounds) | split
      · rw [if_neg (by intro; bounds)]
    · rw [if_neg (by intro; bounds)]
  case adjust n =>
    rw [adjustRemote, widen (4294967295 - s.remote) (by unfold fits64; bounds)]
    simp only [spec, cmp_gt, cmp_le]
    split
    · split
      · rw [widen (s.remote + n) (by unfold fits64; bounds), if_pos (by bounds)]
      · rw [if_neg (by intro; bounds)]
    · rw [if_neg (by intro; bounds)]
  case send n =>
    rw [consumeRemote, widen (s.remote - n) (by unfold fits64; bounds)]
    simp only [spec, cmp_le]
    simp only [test, decide_eq_true_eq]
    repeat' first | rfl | (exfalso; (try simp only [Decidable.not_and_iff_or_not] at *); bounds) | split
  case chunk n m =>
    rw [sendChunkSize, narrow _ (by unfold fits32; bounds)]
    rfl
  case packet n =>
    rw [boundRemotePacketSize]
    simp only [spec, cmp_le, cmp_gt]
    split
    · rw [narrow (min n 32768) (by unfold fits32; bounds)]
      repeat' first | rfl | (exfalso; (try simp only [Decidable.not_and_iff_or_not] at *); bounds) | split
    · rw [if_neg (by intro; bounds)]

theorem histories {s xs last} (ok : valid s) :
    History step advance allowed s xs last ↔
    History (fun a i => some (spec a i)) advance allowed s xs last :=
  sameHistories exactStep preserves ok

end VM.Flow
