/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Separate checks on the contract. Refinement alone would also hold for an
  implementation and a specification which made the same mistake.
-/
import Histories

namespace SSH

/-- This is the only partition of JVM request names used by the interpreter.
    No case folding, partial matches or assumptions about unknown names. -/
theorem request_names (name : String) :
    (kindOf name = .exec ↔ name = "exec") ∧
    (kindOf name = .shell ↔ name = "shell") ∧
    (kindOf name = .subsystem ↔ name = "subsystem") ∧
    ((kindOf name).program = true ↔ name = "exec" ∨ name = "shell" ∨ name = "subsystem") := by
  unfold kindOf
  repeat' split
  all_goals simp_all [Kind.program]

def Spec.valid (s : Spec) : Prop :=
  match s.queue with
  | .free => True
  | .reserved t | .owed t => t.kind.program = true → s.winner = none

/-- No transition can replace a winning program or leave a competing start
    pending. A new generation is the only way to reset this fact. -/
theorem single_program (s : Spec) (cmd : Command) (ok : s.valid) :
    (s.step cmd).1.valid ∧ (s.winner ≠ none → (s.step cmd).1.winner = s.winner) := by
  cases cmd with
  | incoming => exact ⟨ok, fun _ => rfl⟩
  | offer k id =>
      rcases s with ⟨_ | t | t, _ | n⟩ <;> cases k <;> cases id <;>
        simp_all [Spec.step, Spec.valid, Kind.program]
  | abort | write =>
      rcases s with ⟨_ | t | t, w⟩ <;> simp_all [Spec.step, Spec.valid]
  | reply b =>
      rcases s with ⟨_ | t | ⟨n, k⟩, w⟩
      · exact ⟨ok, fun _ => rfl⟩
      · exact ⟨ok, fun _ => rfl⟩
      · cases b <;> cases k <;> simp_all [Spec.step, Spec.valid, Kind.program]

def Safe (b : Bank Spec) : Prop := ∀ ch, (b ch).valid

theorem update_safe (b : Bank Spec) (ch : Nat) (s : Spec)
    (safe : Safe b) (valid : s.valid) : Safe (put b ch s) := by
  intro n
  unfold put
  split
  · exact valid
  · exact safe n

theorem script_safe (script : Script α) (b : Bank Spec) (safe : Safe b) :
    Safe (referenceRun b script).1 := by
  induction script generalizing b with
  | done => exact safe
  | create ch rest ih => exact ih _ (update_safe b ch {} safe trivial)
  | call ch cmd next ih =>
      exact ih _ _ (update_safe b ch _ safe (single_program _ cmd (safe ch)).1)

theorem reachable_valid (events : Nat → Event) (i : Nat) :
    Safe (stateAt events i).bank := by
  induction i with
  | zero => exact fun _ => trivial
  | succ i ih =>
      exact script_safe (schedule (stateAt events i).env (events i)) _ ih

/-- There is no successful channel reply on a reserved, cancelled-before-
    admission, no-reply, already retired, or absent request. -/
theorem requires_issued (s : Spec) (success : Bool) (id : Nat) (b : Bool)
    (r : (s.step (.reply success)).2 = .resolve id b) :
    (∃ kind, s.queue = .owed ⟨id, kind⟩) ∧ success = b ∧
    (s.step (.reply success)).1.queue = .free := by
  rcases s with ⟨_ | t | ⟨n, k⟩, w⟩ <;> simp_all [Spec.step]

theorem reply_bit (s : Spec) (want session : Bool) (report : Option Nat) :
    (s.step (.incoming want session report)).1 = s ∧
    (s.step (.incoming want session report)).2 =
      .respond (if session then report else none)
        (if want then some (session && report.isSome) else none) := by
  cases session <;> exact ⟨rfl, rfl⟩

theorem winning_start (s : Spec) (t : Ticket) (program : t.kind.program = true)
    (owed : s.queue = .owed t) :
    (s.step (.reply true)).1.winner = some t.id := by
  simp [Spec.step, owed, program]

theorem no_second_start (s : Spec) (first : Nat) (won : s.winner = some first)
    (k : Kind) (program : k.program = true) (id : Option Nat) :
    s.step (.offer k id) = (s, .refuse) := by
  cases id <;> simp [Spec.step, program, won]
  cases s.queue <;> rfl

theorem no_reply_preserves_slot (s : Spec) (k : Kind) :
    (s.step (.offer k none)).1 = s := by rfl

theorem shutdown_releases (s : Spec) (cause : Nat) :
    (s.step (.abort cause)).1.queue = .free := by
  rcases s with ⟨_ | t | t, w⟩ <;> rfl

theorem first_result (e : Env) (id : Nat) (old new : Outcome)
    (finished : e.results id = some old) :
    e.finish id new = (e, []) := by
  simp [Env.finish, finished]

theorem prompt_cancel (e : Env) (id : Nat) (c : Invocation)
    (existsCall : e.calls id = some c) (waiting : e.results id = none) :
    (e.finish id .cancelled).2 = [.result id .cancelled] ∧
    (e.finish id .cancelled).1.results id = some .cancelled := by
  simp [Env.finish, existsCall, waiting, put]

theorem no_early_success (e : Env) (id : Nat) (c : Invocation)
    (found : e.calls id = some c) (admitted : c.phase = .admitted)
    (unwritten : c.written = false) (live : e.writerFailure = none) :
    e.resume id = (e, []) := by
  simp [Env.resume, found, admitted, unwritten, live]

theorem settled_survives_shutdown (e : Env) (id : Nat) (c : Invocation) (out : Outcome)
    (found : e.calls id = some c) (admitted : c.phase = .admitted)
    (written : c.written = true) (want : c.request.want = true)
    (decision : c.decision = some out) :
    e.resume id = e.finish id out := by
  simp [Env.resume, found, admitted, written, want, decision]

end SSH
