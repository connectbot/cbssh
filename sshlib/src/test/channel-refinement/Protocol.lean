/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Scheduling contract of SessionChannel, the protocol owner, the channel
  registry, the packet writer and their callers. The same environment can
  drive the SSH contract or the JVM methods. No imports from the JVM proof.
-/
import Scripts

namespace SSH

/-- The payload is an opaque identity for the immutable encoded request body. -/
structure Request where
  name : String
  want : Bool
  payload : Nat
  deriving Repr, DecidableEq

inductive Outcome where
  | returned (value : Bool)
  | failed (cause : Nat)
  | cancelled
  deriving Repr, DecidableEq

inductive Exit where
  | report (value : Nat)
  | unknown
  | cancelled
  deriving Repr, DecidableEq

inductive Packet where
  | request (generation peer caller : Nat) (request : Request)
  | answer (peer : Nat) (success : Bool)
  deriving Repr, DecidableEq

/-- All public and protocol observations, plus queue and promise events for
    testing. The projection dropping internal events also preserves equality. -/
inductive Observation where
  | invoked (id channel : Nat) (request : Request)
  | queued (packet : Packet)
  | writing (packet : Packet)
  | receipt (id : Nat)
  | settled (id : Nat) (outcome : Outcome)
  | result (id : Nat) (outcome : Outcome)
  | exit (channel : Nat) (value : Exit)
  | violation (recipient : Nat)
  deriving Repr, DecidableEq

inductive Event where
  | open (localId peer : Nat) (session : Bool)
  | invoke (id channel : Nat) (request : Request) (valid : Bool := true)
  | select (id : Nat)
  | prepareFailed (id cause : Nat)
  | dispatch (id : Nat) (admissionError : Option Nat := none)
  | cancel (id : Nat)
  | resume (id : Nat)
  | writer
  | receipt
  | writeFailure (cause : Nat)
  | reply (localId : Nat) (success : Bool)
  | incoming (localId : Nat) (want : Bool) (report : Option Nat)
  | cancelExit (channel : Nat)
  | requestClose (channel : Nat)
  | localClose (channel : Nat)
  | remoteClose (localId cause : Nat)
  | shutdown (cause : Nat)
  | retire (channel : Nat)
  | finishExit (channel : Nat)
  | idle
  deriving Repr

/-- select is the last check of the caller's job. A selected command can
    continue independently of its caller, even before its packet is queued. -/
inductive Phase where
  | submitted | selected | admitted | refused | failed (cause : Nat)
  deriving DecidableEq

structure Invocation where
  channel : Nat
  request : Request
  phase : Phase := .submitted
  written : Bool := false
  decision : Option Outcome := none

/-- A generation is an object identity. The two wire IDs may be reused after
    close. A delayed caller or writer callback always refers to its generation. -/
structure Link where
  generation : Nat
  localId : Nat
  peer : Nat
  session : Bool
  sentClose : Bool := false

structure Env where
  next : Nat := 0
  live : List Link := []
  -- A session object retains its peer number after removal from the registry.
  peerNumber : Bank Nat := fun _ => 0
  retiring : List Link := []
  finishing : List Link := []
  calls : Bank (Option Invocation) := fun _ => none
  results : Bank (Option Outcome) := fun _ => none
  exits : Bank (Option Exit) := fun _ => none
  -- The public handle persists after unregister and after disconnect.
  closeRequested : Bank Bool := fun _ => false
  queue : List Packet := []
  active : Option Packet := none
  writerFailure : Option Nat := none
  disconnected : Option Nat := none
  protocolError : Bool := false

abbrev Tick := Env × List Observation

def Env.byLocal (e : Env) (n : Nat) := e.live.find? (·.localId == n)
def Env.byHandle (e : Env) (ch : Nat) := e.live.find? (·.generation == ch)

def Env.updateCall (e : Env) (id : Nat) (change : Invocation → Invocation) : Env :=
  { e with calls := put e.calls id ((e.calls id).map change) }

def Env.finish (e : Env) (id : Nat) (outcome : Outcome) : Tick :=
  if (e.calls id).isSome && (e.results id).isNone then
    ({ e with results := put e.results id (some outcome) }, [.result id outcome])
  else (e, [])

/-- Written receipts and promise completions can arrive in either order.
    A failed write cannot be presented as a successful no-reply send. -/
def Env.resume (e : Env) (id : Nat) : Tick := Id.run do
  let some call := e.calls id | return (e, [])
  let result : Option Outcome := match call.phase with
    | .submitted | .selected => e.disconnected.map Outcome.failed
    | .refused => some (.returned false)
    | .failed cause => some (.failed cause)
    | .admitted =>
        if !call.written then e.writerFailure.map Outcome.failed
        else if call.request.want then call.decision
        else some (.returned true)
  let some out := result | return (e, [])
  return e.finish id out

def Env.settle (e : Env) (id : Nat) (out : Outcome) : Tick :=
  (e.updateCall id (fun q => { q with decision := some out }), [.settled id out])

def Env.report (e : Env) (link : Link) (out : Exit) : Tick :=
  let ch := link.generation
  if link.session && (e.exits ch).isNone then
    ({ e with exits := put e.exits ch (some out) }, [.exit ch out])
  else (e, [])

def Env.enqueue (e : Env) (p : Packet) : Tick :=
  if e.writerFailure.isSome then (e, [])
  else ({ e with queue := e.queue ++ [p] }, [.queued p])

def Env.violation (e : Env) (n : Nat) : Tick :=
  ({ e with protocolError := true }, [.violation n])

def abort (e : Env) (ch cause : Nat) (peerClose : Bool := false) : Script Tick :=
  .call ch (.abort cause peerClose) fun d =>
    match d with
    | .fail id why => .done (e.settle id (.failed why))
    | _ => .done (e, [])

def Env.offer (e : Env) (id : Nat) (q : Invocation) (link : Link)
    (error : Option Nat) : Script Tick := do
  let req := q.request
  let promise := if req.want then some id else none
  let decision ← Script.call q.channel (.offer (kindOf req.name) promise) Script.done
  match decision with
  | .enqueue =>
      if let some why := error then
        let failed := e.updateCall id (fun c => { c with phase := .failed why })
        if req.want then abort failed q.channel why else return (failed, [])
      else
        let sent := e.updateCall id (fun c => { c with phase := .admitted })
        return sent.enqueue (.request q.channel link.peer id req)
  | _ => return (e.updateCall id (fun c => { c with phase := .refused }), [])

def Env.dispatch (e : Env) (id : Nat) (error : Option Nat) : Script Tick := do
  let some q := e.calls id | return (e, [])
  if q.phase != .selected || e.disconnected.isSome then return (e, [])
  let refused := (e.updateCall id (fun c => { c with phase := .refused }), [])
  let some link := e.byHandle q.channel | return refused
  if !link.session || e.closeRequested q.channel then return refused
  e.offer id q link error

def Env.writer (e : Env) : Script Tick := do
  if e.active.isSome || e.writerFailure.isSome then return (e, [])
  let packet :: rest := e.queue | return (e, [])
  if let .request ch _ _ req := packet then
    if req.want then
      let _ ← Script.call ch .write Script.done
  return ({ e with active := some packet, queue := rest }, [.writing packet])

def Env.receipt (e : Env) : Tick :=
  let idle := { e with active := none }
  match e.active with
  | some (.request _ _ id _) =>
      (idle.updateCall id (fun q => { q with written := true }), [.receipt id])
  | _ => (idle, [])

def Env.failWrites (e : Env) (cause : Nat) : Env :=
  if e.writerFailure.isSome then e
  else { e with writerFailure := some cause, active := none, queue := [] }

def Env.reply (e : Env) (n : Nat) (ok : Bool) : Script Tick := do
  let some link := e.byLocal n | return e.violation n
  if !link.session then return e.violation n
  let decision ← Script.call link.generation (.reply ok) Script.done
  match decision with
  | .resolve id b => return e.settle id (.returned b)
  | _ => return e.violation n

def Env.incoming (e : Env) (n : Nat) (want : Bool) (info : Option Nat) : Script Tick := do
  let some link := e.byLocal n | return e.violation n
  if link.sentClose then return (e, [])
  let d ← Script.call link.generation (.incoming want link.session info) Script.done
  let .respond report answer := d | return e.violation n
  let (env, exits) := match report with
    | some value => e.report link (.report value)
    | none => (e, [])
  let some b := answer | return (env, exits)
  let (after, sent) := env.enqueue (.answer link.peer b)
  return (after, exits ++ sent)

def Env.close (e : Env) (ch : Nat) (sent : Bool) : Tick := Id.run do
  if ch >= e.next then return (e, [])
  let closing := { e with closeRequested := put e.closeRequested ch true }
  let some link := e.byHandle ch | return (closing, [])
  if !sent then return (closing, [])
  let live := e.live.map fun l => if l.generation == ch then { l with sentClose := true } else l
  return Env.report { closing with live } link .unknown

def retire (e : Env) (l : Link) (cause : Nat) (peerClose : Bool) : Script Tick :=
  abort { e with finishing := l :: e.finishing } l.generation cause peerClose

def schedule (e : Env) : Event → Script Tick
  | .open n peer session =>
      if e.disconnected.isSome || e.live.any (fun l => l.localId == n || l.peer == peer)
      then .done (e, [])
      else
        let l : Link := { generation := e.next, localId := n, peer, session }
        let peers := put e.peerNumber e.next peer
        let opened := { e with next := e.next + 1, live := l :: e.live, peerNumber := peers }
        .create e.next (.done (opened, []))
  | .invoke id ch req valid =>
      if (e.calls id).isSome || ch >= e.next then .done (e, [])
      else
        let phase := if valid && !e.closeRequested ch then Phase.submitted else Phase.refused
        let call := some { channel := ch, request := req, phase : Invocation }
        .done ({ e with calls := put e.calls id call }, [.invoked id ch req])
  | .select id =>
      if (e.results id).isSome then .done (e, [])
      else .done (e.updateCall id (fun q =>
        if q.phase == .submitted then { q with phase := .selected } else q), [])
  | .prepareFailed id cause =>
      .done (e.updateCall id (fun q =>
        if q.phase == .selected then { q with phase := .failed cause } else q), [])
  | .dispatch id error => e.dispatch id error
  | .resume id => .done (e.resume id)
  | .cancel id => .done (e.finish id .cancelled)
  | .writer => e.writer
  | .receipt => .done e.receipt
  | .writeFailure c => .done (e.failWrites c, [])
  | .reply n b =>
      if e.protocolError || e.disconnected.isSome then .done (e, []) else e.reply n b
  | .incoming n w r =>
      if e.protocolError || e.disconnected.isSome then .done (e, []) else e.incoming n w r
  | .cancelExit ch =>
      match (e.live ++ e.retiring ++ e.finishing).find? (·.generation == ch) with
      | none => .done (e, [])
      | some link => .done (e.report link .cancelled)
  | .requestClose ch => .done (e.close ch false)
  | .localClose ch => .done (e.close ch true)
  | .remoteClose n cause =>
      if e.protocolError || e.disconnected.isSome then .done (e, [])
      else match e.byLocal n with
      | none => .done (e.violation n)
      | some link => retire { e with live := e.live.filter (·.localId != n) } link cause true
  | .shutdown cause =>
      if e.disconnected.isSome then .done (e, [])
      else
        -- The registry unpublishes all its entries at once. Subsequent
        -- completions and caller continuations can run in arbitrary order.
        .done ({ e.failWrites cause with disconnected := some cause, live := [], retiring := e.live }, [])
  | .retire ch =>
      match e.disconnected, e.retiring.find? (·.generation == ch) with
      | some cause, some link =>
          retire { e with retiring := e.retiring.filter (·.generation != ch) } link cause false
      | _, _ => .done (e, [])
  | .finishExit ch =>
      match e.finishing.find? (·.generation == ch) with
      | some link =>
          let next := { e with finishing := e.finishing.filter (·.generation != ch) }
          .done (next.report link .unknown)
      | _ => .done (e, [])
  | .idle => .done (e, [])

end SSH
