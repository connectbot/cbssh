/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Check the scheduling contract's routing and shutdown rules independently
  of the compiled-method equivalence.
-/
import Histories

namespace SSH

/-- Cancelling or resuming a continuation has no authority over a promise.
    Sending CLOSE leaves an in-flight peer reply eligible until peer CLOSE. -/
theorem observer_isolation (w : Abstract) (n : Nat) :
    (abstractStep w (.cancel n)).1.bank = w.bank ∧
    (abstractStep w (.resume n)).1.bank = w.bank ∧
    (abstractStep w (.requestClose n)).1.bank = w.bank ∧
    (abstractStep w (.localClose n)).1.bank = w.bank := by
  exact ⟨rfl, rfl, rfl, rfl⟩

theorem writer_head (w : Abstract) (ch peer id : Nat) (req : Request)
    (rest : List Packet) (idle : w.env.active = none) (live : w.env.writerFailure = none)
    (queued : w.env.queue = .request ch peer id req :: rest) (want : req.want = true)
    (reserved : (w.bank ch).queue = .reserved ⟨id, kindOf req.name⟩) :
    let after := abstractStep w .writer
    after.2 = [.writing (.request ch peer id req)] ∧ after.1.env.queue = rest ∧
    (after.1.bank ch).queue = .owed ⟨id, kindOf req.name⟩ := by
  simp [abstractStep, schedule, Env.writer, idle, live, queued, want, pure, bind,
        Script.bind, referenceRun, Spec.step, reserved, put]

theorem routed_reply (w : Abstract) (n : Nat) (success : Bool) (l : Link) (t : Ticket)
    (live : w.env.disconnected = none) (ok : w.env.protocolError = false)
    (found : w.env.byLocal n = some l) (session : l.session = true)
    (owed : (w.bank l.generation).queue = .owed t) :
    let after := abstractStep w (.reply n success)
    after.2 = [.settled t.id (.returned success)] ∧
    (after.1.bank l.generation).queue = .free ∧
    ∀ other, other ≠ l.generation → after.1.bank other = w.bank other := by
  simp [abstractStep, schedule, ok, live, Env.reply, found, session,
        pure, bind, Script.bind, referenceRun, Spec.step, owed, Env.settle, put]
  intro other different
  simp [different]

theorem premature_reply (w : Abstract) (n : Nat) (success : Bool) (l : Link)
    (live : w.env.disconnected = none) (ok : w.env.protocolError = false)
    (found : w.env.byLocal n = some l) (session : l.session = true)
    (notOwed : ∀ t, (w.bank l.generation).queue ≠ .owed t) :
    (abstractStep w (.reply n success)).2 = [.violation n] := by
  cases pending : (w.bank l.generation).queue with
  | owed t => exact False.elim (notOwed t pending)
  | free | reserved =>
      simp [abstractStep, schedule, ok, live, Env.reply, found, session,
            pure, bind, Script.bind, referenceRun, Spec.step, pending, Env.violation]

/-- Requests and responses travel in opposite channel ID namespaces. -/
theorem peer_recipient (w : Abstract) (n : Nat) (l : Link) (want : Bool) (info : Option Nat)
    (live : w.env.disconnected = none) (ok : w.env.protocolError = false)
    (writer : w.env.writerFailure = none) (found : w.env.byLocal n = some l)
    (openForReplies : l.sentClose = false) :
    (abstractStep w (.incoming n want info)).1.env.queue =
      if want then w.env.queue ++ [.answer l.peer (l.session && info.isSome)]
      else w.env.queue := by
  cases want <;> cases info <;> cases session : l.session <;>
    simp [abstractStep, schedule, ok, live, Env.incoming, found, openForReplies,
          pure, bind, Script.bind, referenceRun, Spec.step, session, Env.report,
          Env.enqueue, writer] <;>
    split <;> simp [writer]

/-- No receives can target a disconnected session. Retirement and caller
    continuations need not be scheduled in any particular order. -/
theorem shutdown_unpublishes (w : Abstract) (cause : Nat)
    (live : w.env.disconnected = none) :
    let after := (abstractStep w (.shutdown cause)).1
    after.env.live = [] ∧ after.env.retiring = w.env.live ∧
      after.env.disconnected = some cause ∧ after.bank = w.bank := by
  simp [abstractStep, schedule, live, referenceRun]

theorem retire_owed (w : Abstract) (l : Link) (t : Ticket) (cause : Nat)
    (stopping : w.env.disconnected = some cause)
    (found : w.env.retiring.find? (·.generation == l.generation) = some l)
    (pending : (w.bank l.generation).queue = .owed t ∨
               (w.bank l.generation).queue = .reserved t) :
    let after := abstractStep w (.retire l.generation)
    after.2 = [.settled t.id (.failed cause)] ∧
    (after.1.bank l.generation).queue = .free := by
  rcases pending with h | h <;>
    simp [abstractStep, schedule, stopping, found, retire, abort, referenceRun,
          Spec.step, h, Env.settle, put]

theorem close_owed (w : Abstract) (n cause : Nat) (l : Link) (t : Ticket)
    (live : w.env.disconnected = none) (ok : w.env.protocolError = false)
    (found : w.env.byLocal n = some l)
    (pending : (w.bank l.generation).queue = .owed t ∨
               (w.bank l.generation).queue = .reserved t) :
    let after := abstractStep w (.remoteClose n cause)
    after.2 = [.settled t.id (.failed cause)] ∧
    (after.1.bank l.generation).queue = .free := by
  rcases pending with h | h <;>
    simp [abstractStep, schedule, ok, live, found, retire, abort, referenceRun,
          Spec.step, h, Env.settle, put]

end SSH
