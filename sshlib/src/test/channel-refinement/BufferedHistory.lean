/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  The owner may run any number of actions between buffer and drain. An
  absent reservation, duplicate or stale owner emits a protocol error,
  never a dispatch. Actual termination after such an error is a driver
  obligation, as is classifying fresh packets versus replays.
-/
import Arrival
import TheoremActors

namespace SSH.Actors

abbrev Reader := Machine × Backlog
abbrev Oracle := Model × Backlog
abbrev Result := Output × Arrival

def pack (w : Oracle) : Reader := (encode w.1, w.2)
def first : Oracle := (start, some [])

def predict (w : Oracle) (op : Opportunity) : Oracle × Result :=
  let (q, cmd, a) := route w.1 w.2 op
  let (next, out) := reference w.1 cmd
  ((next, q), out, a)

def readStep (w : Reader) (op : Opportunity) : Option (Reader × Result) := do
  let (q, cmd, a) ← readPacket w.1 w.2 op
  let (next, out) ← run w.1 cmd
  return ((next, q), out, a)

theorem read_exact (w : Oracle) (ok : well w.1) (op : Opportunity) :
    readStep (pack w) op = some (pack (predict w op).1, (predict w op).2) := by
  simp only [readStep, pack, route_exact _ ok, bind, Option.bind, step_exact _ ok, predict]
  rfl

def before (xs : Nat → Opportunity) : Nat → Oracle
  | 0 => first
  | i + 1 => (predict (before xs i) (xs i)).1

def routed (xs : Nat → Opportunity) (i : Nat) : Input :=
  (route (before xs i).1 (before xs i).2 (xs i)).2.1

theorem reader_well (xs : Nat → Opportunity) (i : Nat) : well (before xs i).1 := by
  induction i with
  | zero => exact starts_well
  | succ i ih => exact progress _ ih (routed xs i)

theorem reader_total (xs : Nat → Opportunity) :
    ∃ actual : Nat → Reader, actual 0 = pack first ∧
      ∀ i, readStep (actual i) (xs i) =
        some (actual (i + 1), (predict (before xs i) (xs i)).2) :=
  ⟨fun i => pack (before xs i), rfl, fun i => read_exact _ (reader_well xs i) _⟩

theorem buffered_execution (xs : Nat → Opportunity) (states : Nat → Reader) (seen : Nat → Result)
    (init : states 0 = pack first)
    (runs : ∀ i, readStep (states i) (xs i) = some (states (i + 1), seen i)) :
    permittedHistory (events (routed xs)) (fun i => visible (seen i).1.1) ∧
      ∀ i, states i = pack (before xs i) ∧ seen i = (predict (before xs i) (xs i)).2 := by
  have step (i : Nat) (h : states i = pack (before xs i)) :
      (states (i + 1), seen i) = (pack (before xs (i + 1)), (predict (before xs i) (xs i)).2) := by
    apply Option.some.inj
    rw [← runs i, h, read_exact _ (reader_well xs i)]
    rfl
  have state (i : Nat) : states i = pack (before xs i) := by
    induction i with
    | zero => exact init
    | succ i ih => exact congrArg Prod.fst (step i ih)
  have result (i : Nat) : seen i = (predict (before xs i) (xs i)).2 :=
    congrArg Prod.snd (step i (state i))
  have steps (i : Nat) :
      run (states i).1 (routed xs i) = some ((states (i + 1)).1, (seen i).1) := by
    rw [state, state, result]
    exact step_exact _ (reader_well xs i) _
  exact ⟨(every_actor_execution (routed xs) (fun i => (states i).1)
    (fun i => (seen i).1) (congrArg Prod.fst init) steps).1, fun i => ⟨state i, result i⟩⟩

def readMany (s : Reader) : List Opportunity → Option (Reader × List Result)
  | [] => some (s, [])
  | op :: xs => do
    let (next, out) ← readStep s op
    let (last, rest) ← readMany next xs
    return (last, out :: rest)

def predicted (w : Oracle) : List Opportunity → Oracle × List Result
  | [] => (w, [])
  | op :: xs =>
    let (next, out) := predict w op
    let (last, rest) := predicted next xs
    (last, out :: rest)

/-- Prefixes may end with replies buffered, before a transport receipt or
    before the caller observes a result. No quiescence assumption. -/
theorem buffered_prefix (xs : List Opportunity) (w : Oracle) (ok : well w.1) :
    readMany (pack w) xs = some (pack (predicted w xs).1, (predicted w xs).2) ∧
      (predicted w xs).2.length = xs.length := by
  induction xs generalizing w with
  | nil => exact ⟨rfl, rfl⟩
  | cons op xs ih =>
    have next : well (predict w op).1.1 := progress w.1 ok (route w.1 w.2 op).2.1
    obtain ⟨runs, len⟩ := ih _ next
    simp only [readMany, predicted, read_exact _ ok op, bind, Option.bind, runs, List.length_cons, len]
    exact ⟨rfl, trivial⟩

end SSH.Actors
