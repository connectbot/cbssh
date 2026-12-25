/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import KeyMethods
import Writer

namespace VM.Keys

def pendingStep (d : Side) (io : Nat) : Material → Option Outcome
  | .aead x => aead d io (some x)
  | .pair x y etm => pair d io etm (some x) (some y)

theorem pendingExact (d : Side) (io : Nat) (k : Material) :
    pendingStep d io k = some (transfer d io k) := by
  cases k with
  | aead x => exact aeadInstall d io (some x)
  | pair x y mode => exact pairInstall d io mode (some x) (some y)

theorem enabledExact (d : Side) (a c m : Option Nat) (k : Material) :
    enable d a c m k = some (replace d a c m k) := by
  cases k with
  | aead x => exact enableAead d a c m x
  | pair x y mode => exact enablePair d a c m x y mode

/-- Inline successful calls at their checked positions. Each individual
    method theorem checks both the receiver and all arguments at that
    position. The model assumes normal returns from external providers. -/
def body (result : Option Outcome) : Option (List Effect) :=
  match result with
  | some ⟨.done, effects⟩ => some effects
  | _ => none

def step (s : Epochs) : Input → Option Outcome
  | .beginKex => Writer.step s.holds .beginKex
  | .switch d k ctx => do
    let (a, c, m) := providers (selected s d).active
    let calls ← body (outer d ctx)
    let moved ← body (pendingStep d ctx.io k)
    let installed ← body (enable d a c m k)
    let resetLog ← if ctx.strict then body (sequenceReset d) else some []
    let release ← bySide d (body (Writer.step s.holds .releaseGate)) (some [])
    let first := calls.take 1 ++ moved.take 1 ++ installed ++ moved.drop 1
    let rest := calls.drop 1
    let beforeGate := if ctx.strict then 2 else 1
    some (finished (first ++ rest.take beforeGate ++ resetLog ++ rest.drop beforeGate ++ release))

theorem beginExact (s : Epochs) (h : valid s) (enabled : allowed s .beginKex) :
    Writer.step s.holds .beginKex = some (finished [.put .keyExchanges (.i (s.holds + 1))]) := by
  have bound : Writer.valid s.holds := ⟨h.1, h.2.1⟩
  rw [Writer.exactStep _ .beginKex bound trivial]
  simp only [Writer.spec, if_pos (show s.holds < 2147483647 from enabled)]

theorem releaseExact (s : Epochs) (h : valid s) (enabled : 0 < s.holds) :
    Writer.step s.holds .releaseGate = some (finished [.put .keyExchanges (.i (s.holds - 1))]) := by
  have bound : Writer.valid s.holds := ⟨h.1, h.2.1⟩
  rw [Writer.exactStep _ .releaseGate bound trivial]
  simp only [Writer.spec, if_pos enabled]

theorem exactStep (s : Epochs) (i : Input) (h : valid s) (e : allowed s i) :
    step s i = some (spec s i) := by
  cases i with
  | beginKex => exact beginExact s h e
  | switch d k ctx =>
    rcases ctx with ⟨io, p, w, compressor, immediate, strict⟩
    cases d with
    | send =>
      cases strict <;> cases k <;>
        simp [step, spec, switchLog, installKeys, pendingExact, enabledExact, resetSequence,
          releaseExact s h e, body, bySide, callback, reset, transfer, replace, finished, List.append_assoc]
    | receive =>
      cases strict <;> cases k <;>
        simp [step, spec, switchLog, installKeys, pendingExact, enabledExact, resetSequence,
          body, bySide, callback, reset, transfer, replace, finished, List.append_assoc]

theorem histories {s xs last} (ok : valid s) :
    History step advance allowed s xs last ↔
    History (fun a i => some (spec a i)) advance allowed s xs last :=
  sameHistories exactStep preserves ok

/-- A completed NEWKEYS cannot let ordinary packets through a later hold. -/
theorem stillGated (s : Epochs) (k : Material) (ctx : Context) (h : valid s) (hold : 1 < s.holds)
    (o : Outcome) (switched : step s (.switch .send k ctx) = some o)
    (t : Int) (ordinary : ¬Writer.control t) :
    Writer.step (advance s (.switch .send k ctx) o).holds (.select t) =
      some (boolResult false) := by
  rw [exactStep _ _ h (by unfold allowed; bounds)] at switched
  cases switched
  exact Writer.noOrdinaryDuringKex _ _ (overlap s k ctx hold) ordinary

end VM.Keys
