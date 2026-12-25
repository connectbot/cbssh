/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  A separate specification of permitted wire behavior. The relation sees
  requests queued by the owner, selection by the FIFO writer, receipts and
  successful or unsuccessful peer decisions. It cannot run the scheduler.
-/
import Causality
import Safety

namespace SSH

def wire (trace : List Observation) : List Observation :=
  trace.filter fun obs => match obs with
    | .queued _ | .writing _ | .receipt _ | .settled _ (.returned _) => true
    | _ => false

abbrev Port := List Packet × Option Packet × List Observation

def port (t : Tick) : Port := (t.1.queue, t.1.active, wire t.2)

def appendPacket (w : Abstract) (p : Packet) : Port :=
  (w.env.queue ++ [p], w.env.active, [.queued p])

inductive WireStep (w : Abstract) : Event → Port → Prop
  | idle (ev) : WireStep w ev (w.env.queue, w.env.active, [])
  | stop (ev) : WireStep w ev ([], none, [])
  | request (id : Nat) (q : Invocation) (l : Link)
      (call : w.env.calls id = some q) (link : w.env.byHandle q.channel = some l)
      (selected : q.phase = .selected) (live : w.env.disconnected = none)
      (session : l.session = true) (openChannel : w.env.closeRequested q.channel = false) :
      WireStep w (.dispatch id none) (appendPacket w (.request q.channel l.peer id q.request))
  | answer (localId : Nat) (report : Option Nat) (l : Link)
      (found : w.env.byLocal localId = some l) (openChannel : l.sentClose = false) :
      WireStep w (.incoming localId true report)
        (appendPacket w (.answer l.peer (l.session && report.isSome)))
  | send (p : Packet) (rest : List Packet) (queue : w.env.queue = p :: rest)
      (available : w.env.active = none) :
      WireStep w .writer (rest, some p, [.writing p])
  | written (ch peer id : Nat) (req : Request)
      (active : w.env.active = some (.request ch peer id req)) :
      WireStep w .receipt (w.env.queue, none, [.receipt id])
  | clear : WireStep w .receipt (w.env.queue, none, [])
  | reply (n : Nat) (b : Bool) (l : Link) (ticket : Ticket)
      (found : w.env.byLocal n = some l) (session : l.session = true)
      (owing : (w.bank l.generation).queue = .owed ticket) :
      WireStep w (.reply n b) (w.env.queue, w.env.active, [.settled ticket.id (.returned b)])

theorem resume_idle (e : Env) (i : Nat) :
    port (e.resume i) = (e.queue, e.active, []) := by
  simp only [Env.resume, Env.finish]
  repeat' first | rfl | split

theorem wire_request (w : Abstract) (i : Nat) (err : Option Nat) (q : Invocation) (l : Link)
    (call : w.env.calls i = some q) (link : w.env.byHandle q.channel = some l)
    (enabled : ¬(q.phase != Phase.selected || w.env.disconnected.isSome) = true)
    (ready : ¬(!l.session || w.env.closeRequested q.channel) = true)
    (accepted : ∀ cause, err = some cause → False) :
    WireStep w (.dispatch i err) (appendPacket w (.request q.channel l.peer i q.request)) := by
  cases err with
  | some why => exact False.elim (accepted why rfl)
  | none =>
      simp at enabled ready
      exact .request _ _ _ call link enabled.1 enabled.2 ready.1 ready.2

theorem wire_answer (w : Abstract) (n : Nat) (want : Bool) (report : Option Nat)
    (l : Link) (info : Option Nat) (b : Bool)
    (found : w.env.byLocal n = some l) (openChan : ¬l.sentClose = true)
    (answer : ((w.bank l.generation).step (.incoming want l.session report)).2 =
      .respond info (some b)) :
    WireStep w (.incoming n want report) (appendPacket w (.answer l.peer b)) := by
  rw [(reply_bit _ _ _ _).2] at answer
  cases want <;> simp at answer
  rw [← answer.2]
  exact .answer _ _ _ found (by simpa using openChan)

theorem wire_reply (w : Abstract) (n id : Nat) (ok b : Bool) (l : Link)
    (found : w.env.byLocal n = some l) (session : ¬(!l.session) = true)
    (resolved : ((w.bank l.generation).step (.reply ok)).2 = .resolve id b) :
    WireStep w (.reply n ok) (w.env.queue, w.env.active, [.settled id (.returned b)]) := by
  obtain ⟨⟨kind, owed⟩, rfl, _⟩ := requires_issued _ _ _ _ resolved
  exact .reply _ _ _ _ found (by simpa using session) owed

set_option maxHeartbeats 1600000

theorem wire_boundary (w : Abstract) (ev : Event) :
    WireStep w ev (port ((abstractStep w ev).1.env, (abstractStep w ev).2)) := by
  change WireStep w ev (port (referenceRun w.bank (schedule w.env ev)).2)
  cases ev <;>
    simp only [schedule, Env.dispatch, Env.offer, Env.writer, Env.receipt, resume_idle,
      Env.finish, Env.updateCall, Env.failWrites, Env.incoming, Env.report,
      Env.enqueue, Env.violation, Env.close, Env.reply, Env.settle, abort,
      retire, pure, bind, Script.bind, referenceRun] <;>
    repeat' first
      | exact WireStep.idle _
      | exact WireStep.stop _
      | exact WireStep.clear
      | simp only [referenceRun]
      | split
  all_goals
    first
      | refine .send _ _ (by assumption) ?_
        simp_all
      | exact .written _ _ _ _ (by assumption)
      | apply wire_request <;> assumption
      | apply wire_reply <;> assumption
      | apply wire_answer <;> assumption

end SSH
