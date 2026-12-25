/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  RFC 4254 section 6.5 counts successful program starts at the peer's
  decision, even if the caller left or the transport lost the receipt.
-/
import Replies

namespace SSH

def Won (a : Ledger) (ch id : Nat) :=
  ch < a.next ∧ (a.bank ch).winner = some id

theorem Change.winner {a b : Ledger} {seen : List Observation}
    (step : Change a seen b) (safe : Safe a.bank) {ch id : Nat} (won : Won a ch id) :
    Won b ch id := by
  obtain ⟨before, success⟩ := won
  cases step with
  | idle | fail | localClose => exact ⟨before, success⟩
  | «open» =>
      exact ⟨Nat.lt_succ_of_lt before, by simp [put, Nat.ne_of_lt before, success]⟩
  | answer =>
      unfold Ledger.push
      split <;> exact ⟨before, success⟩
  | dispatch l i r =>
      simp only [Ledger.dispatch, Ledger.push, Ledger.store, Won]
      repeat' first | exact ⟨before, success⟩ | split
      all_goals by_cases eq : ch = l.generation <;> simp_all [put]
  | remoteClose | writing | reply =>
      have keep (c : Nat) (cmd : Command) :
          (put a.bank c ((a.bank c).step cmd).1 ch).winner = some id := by
        by_cases eq : ch = c
        · subst c
          simp only [put, ↓reduceIte]
          rw [(single_program _ cmd (safe ch)).2 (by simp [success]), success]
        · simp [put, eq, success]
      all_goals
        simp only [Won, Ledger.write, Ledger.store]
        repeat' first | exact ⟨before, success⟩ | exact ⟨before, keep _ _⟩ | split

theorem winner_persists (events : Nat → Event) (i j ch id : Nat) (before : i ≤ j)
    (live : (stateAt events j).env.disconnected = none)
    (won : Won (ledger (stateAt events i).bank (stateAt events i).env) ch id) :
    Won (ledger (stateAt events j).bank (stateAt events j).env) ch id := by
  induction before with
  | refl => exact won
  | @step k _ ih =>
      have step := ledger_boundary (stateAt events k) (events k) live
      exact step.2.winner (reachable_valid events k) (ih step.1)

def accepted (actual : Nat → Concrete) (seen : Nat → List Observation) (ch i : Nat) : Prop :=
  ∃ id req, ((actual i).env.calls id).map origin = some (ch, req) ∧
    (kindOf req.name).program = true ∧ .settled id (.returned true) ∈ seen i

theorem start_effect (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i))
    (ch i : Nat) (ok : accepted actual seen ch i) :
    (stateAt events i).env.disconnected = none ∧
    ((stateAt events i).bank ch).winner = none ∧
    ∃ id, Won (ledger (stateAt events (i + 1)).bank (stateAt events (i + 1)).env) ch id := by
  obtain ⟨id, req, call, program, reply⟩ := ok
  have linked := infinite_refinement events actual seen start runs
  obtain ⟨l, r, _, _, ev, found, originEq, owed, _⟩ :=
    reply_ownership events actual seen start runs id i true reply
  rw [(linked i).1] at call
  change ((stateAt events i).env.calls id).map origin = _ at call
  rw [call] at originEq
  obtain ⟨rfl, rfl⟩ := Prod.mk.inj (Option.some.inj originEq)
  have outputs (j : Nat) : (abstractStep (stateAt events j) (events j)).2 = seen j :=
    congrArg Prod.snd (linked j).2
  rw [← outputs i, ev] at reply
  have enabled : ((stateAt events i).env.protocolError ||
      (stateAt events i).env.disconnected.isSome) = false ∧ l.session = true := by
    cases guard : ((stateAt events i).env.protocolError ||
      (stateAt events i).env.disconnected.isSome) <;> cases sess : l.session <;>
      simp [abstractStep, schedule, guard, Env.reply, found, sess, pure, bind,
        Script.bind, referenceRun, Env.violation] at reply ⊢
  have live : (stateAt events i).env.disconnected = none := by
    simpa using (Bool.or_eq_false_iff.mp enabled.1).2
  have valid := reachable_valid events i l.generation
  simp [Spec.valid, owed, program] at valid
  have bound := (reachable_ownership events seen outputs i live).bound l
    (List.mem_of_find?_eq_some found)
  refine ⟨live, valid, id, ?_⟩
  simp [stateAt, abstractStep, schedule, ev, enabled.1, Env.reply, found, enabled.2, pure, bind,
    Script.bind, referenceRun, Spec.step, owed, program, Env.settle, Env.updateCall, Won, ledger, put]
  exact bound

theorem one_accepted_program (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i))
    (ch i j : Nat) (earlier : i < j) (first : accepted actual seen ch i) :
    ¬accepted actual seen ch j := by
  intro second
  obtain ⟨_, _, id, won⟩ := start_effect events actual seen start runs ch i first
  obtain ⟨live, empty, _⟩ := start_effect events actual seen start runs ch j second
  have kept := (winner_persists events (i + 1) j ch id earlier live won).2
  simp [ledger, empty] at kept

end SSH
