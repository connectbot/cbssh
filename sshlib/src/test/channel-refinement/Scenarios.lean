/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Observable test vectors for the coroutine and packet adapters. Run only the
  independent abstract interpreter here, never the extracted instructions.
-/
import Protocol
open SSH

abbrev Operation := String × Nat

def scenarios : List (String × List Operation) := [
  ("ordinary", [("open", 87), ("exec", 0), ("success", 0)]),
  ("wrongLocal", [("open", 44), ("exec", 0), ("success", 44)]),
  ("unknownChannel", [("open", 19), ("unknown", 19)]),
  ("duplicate", [("open", 53), ("shell", 0), ("success", 0), ("failure", 0)]),
  ("unsigned", [("open", 4294967295), ("exec", 0), ("status", 0),
      ("failure", 0), ("unknown", 0), ("remote", 0)]),
  ("cancelStop", [("open", 67), ("pty", 0), ("cancel", 0), ("stop", 0)]),
  ("cancelClose", [("open", 75), ("exec", 0), ("cancel", 0), ("remote", 0)]),
  ("siblingClose", [("open", 1), ("open", 0), ("exec", 0), ("shell", 1),
      ("remote", 0), ("success", 1), ("stop", 0)]),
  ("retryBeforeReceipt", [("open", 12), ("pause", 0), ("shell", 0), ("failure", 0),
      ("subsystem", 0), ("release", 0), ("success", 0)]),
  ("crossed", [("open", 1), ("open", 0), ("pause", 0), ("exec", 1), ("pty", 0),
      ("success", 1), ("unknown", 0), ("status", 1), ("release", 0),
      ("failure", 0), ("remote", 0), ("signal", 1), ("stop", 0)]),
  ("cancelSuccess", [("open", 80), ("exec", 0), ("cancel", 0), ("success", 0),
      ("shell", 0), ("subsystem", 0), ("exec", 0), ("resize", 0)]),
  ("cancelFailure", [("open", 71), ("shell", 0), ("cancel", 0), ("exec", 0),
      ("silent", 0), ("failure", 0), ("subsystem", 0), ("success", 0), ("shell", 0)]),
  ("independent", [("open", 61), ("open", 23), ("exec", 0), ("exec", 1),
      ("success", 1), ("status", 1), ("failure", 0), ("shell", 0),
      ("unknown", 0), ("success", 0), ("remote", 1), ("stop", 0)]),
  ("silent", [("open", 71), ("agent", 0), ("silent", 0), ("env", 0),
      ("quiet", 0), ("failure", 0), ("pty", 0), ("success", 0),
      ("shell", 0), ("success", 0), ("signal", 0), ("status", 0)]),
  ("earlyCancel", [("open", 48), ("before", 0), ("exec", 0), ("success", 0)]),
  ("submittedCancel", [("open", 23), ("submitted", 0), ("exec", 0), ("success", 0)]),
  ("lateReceipt", [("open", 90), ("pause", 0), ("exec", 0), ("success", 0),
      ("subsystem", 0), ("release", 0), ("remote", 0)]),
  ("queued", [("open", 70), ("pause", 0), ("resize", 0), ("pty", 0), ("shell", 0),
      ("cancel", 1), ("release", 0), ("success", 0), ("shell", 0), ("success", 0)]),
  ("closeQueued", [("open", 73), ("pause", 0), ("resize", 0), ("exec", 0),
      ("remote", 0), ("release", 0)]),
  ("halfClose", [("open", 7), ("exec", 0), ("local", 0), ("status", 0),
      ("resize", 0), ("success", 0), ("remote", 0), ("stop", 0), ("shell", 0)]),
  ("localInput", [("open", 72), ("invalid", 0), ("exec", 0), ("cancelExit", 0),
      ("status", 0), ("failure", 0), ("stop", 0), ("invalid", 0), ("shell", 0)]),
  ("replace", [("open", 66), ("env", 0), ("remote", 0), ("open", 66),
      ("shell", 1), ("success", 1), ("exec", 0), ("signal", 1)]),
  ("directReuse", [("open", 27), ("remote", 0), ("open", 27),
      ("stale", 0), ("exec", 1), ("success", 1)]),
  ("shutdown", [("open", 69), ("open", 65), ("shell", 0), ("pty", 1),
      ("cancel", 0), ("stop", 0)]),
  ("writeLoss", [("open", 68), ("pause", 0), ("shell", 0), ("success", 0),
      ("stop", 0)]),
  ("writeFailure", [("open", 1), ("open", 0), ("pause", 0), ("exec", 1),
      ("pty", 0), ("success", 1), ("writeError", 0)]),
  ("writeCancelled", [("open", 54), ("pause", 0), ("shell", 0), ("cancel", 0),
      ("writeError", 0)]),
  ("unsolicited", [("open", 55), ("silent", 0), ("success", 0)]),
  ("earlyReply", [("open", 64), ("pause", 0), ("resize", 0), ("exec", 0),
      ("failure", 0), ("timeout", 0)])
]

/-- Each program name as both first request and retry, across peer decisions
    and caller cancellation. A second peer reply is possible only on retry. -/
def programPairs : List (String × List Operation) := Id.run do
  let mut pairs := []
  let names := ["exec", "shell", "subsystem"]
  for first in names do
    for second in names do
      for decision in ["success", "failure"] do
        for cancelled in [false, true] do
          let name := s!"{first}-{decision}-{cancelled}-{second}"
          let cancel := if cancelled then [("cancel", 0)] else []
          let retry := if decision == "failure" then [("success", 0)] else []
          let ops := [("open", 93), (first, 0)] ++ cancel ++
            [(decision, 0), (second, 0)] ++ retry
          pairs := (name, ops) :: pairs
  return pairs

/-- A completed write and a peer response can reach the owner before the
    original caller runs again. Stop prevents sending further peer input. -/
def orders : Nat → List String → List (List String)
  | 0, _ => [[]]
  | k + 1, xs => xs.flatMap fun x => (orders k (xs.erase x)).map (x :: ·)

def races : List (String × List Operation) := Id.run do
  let mut traces := []
  for verdict in ["success", "failure", "absent"] do
    let actions := ["stop", "resume", "cancel", "release"] ++
      if verdict == "absent" then [] else [verdict]
    for order in orders actions.length actions do
      if verdict == "absent" || order.idxOf verdict < order.idxOf "stop" then
        let name := "race-" ++ String.intercalate "-" order
        let ops := [("open", 51), ("pause", 0), ("held", 0)] ++ order.map (·, 0)
        traces := (name, ops) :: traces
  return traces

def request (op : String) (id : Nat) : Request :=
  match op with
  | "agent" => ⟨"auth-agent-req@openssh.com", false, id⟩
  | "silent" => ⟨"env", false, id⟩
  | "invalid" => ⟨"env", true, id⟩
  | "resize" => ⟨"window-change", false, id⟩
  | "pty" => ⟨"pty-req", true, id⟩
  | "before" | "submitted" | "stale" => ⟨"shell", true, id⟩
  | "held" => ⟨"exec", true, id⟩
  | name => ⟨name, true, id⟩

structure Snapshot where
  env : Env := {}
  bank : Bank Spec := fun _ => {}
  count : Nat := 0
  paused : Bool := false
  writeError : Bool := false
  heldCaller : Option Nat := none
  sent : List Packet := []

def advance (s : Snapshot) (event : Event) : Snapshot :=
  let (bank, env, observations) := referenceRun s.bank (schedule s.env event)
  let writing := observations.filterMap fun obs => match obs with
    | .writing p => some p
    | _ => none
  { s with bank, env, sent := s.sent ++ writing }

/-- Unwritten packets fail at the writer. The registry subsequently
    retires unanswered requests with the packet loop's own cause. -/
def disconnect (s : Snapshot) (cause : Nat) : Snapshot :=
  advance (advance s (.writeFailure 7)) (.shutdown cause)

def input (s : Snapshot) (op : String) (n : Nat) : Snapshot :=
  match op with
  | "open" => advance s (.open s.env.next n true)
  | "cancel" => advance s (.cancel n)
  | "cancelExit" => advance s (.cancelExit n)
  | "success" | "failure" => advance s (.reply n (op == "success"))
  | "status" => advance s (.incoming n true (some 23))
  | "signal" => advance s (.incoming n false (some 74))
  | "quiet" | "unknown" => advance s (.incoming n (op == "unknown") none)
  | "local" => advance (advance s (.requestClose n)) (.localClose n)
  | "remote" => advance (advance s (.remoteClose n 4)) (.finishExit n)
  | "stop" => disconnect s 5
  | "timeout" => disconnect s 6
  | "pause" => { s with paused := true }
  | "resume" => { s with heldCaller := none }
  | "release" => advance { s with paused := false } .receipt
  | "writeError" => disconnect { s with paused := false, writeError := true } 5
  | _ =>
      let id := s.count
      let held := if op == "held" then some id else s.heldCaller
      let called := advance { s with count := id + 1, heldCaller := held }
        (.invoke id n (request op id) (op != "invalid"))
      if op == "before" || op == "submitted" then advance called (.cancel id)
      else advance (advance called (.select id)) (.dispatch id none)

/-- Run to quiescence on the test dispatcher. Only an explicit gate delays
    the active receipt. Packet-loop errors trigger connection shutdown. -/
def barrier (s : Snapshot) : Snapshot := Id.run do
  let mut after := s
  if s.env.protocolError && !s.paused then after := disconnect after 6
  for ch in [:s.env.next] do
    after := advance (advance after (.retire ch)) (.finishExit ch)
  for _ in [:s.env.queue.length] do
    after := advance after .writer
    if !s.paused then after := advance after .receipt
  for id in [:s.count] do
    if s.heldCaller != some id then after := advance after (.resume id)
  return after

def packet : Packet → String
  | .request _ peer _ req =>
      let detail := match req.name with
        | "exec" => s!"cmd{req.payload}"
        | "env" => s!"LANG=value{req.payload}"
        | "subsystem" => "sftp"
        | "pty-req" => s!"tty{req.payload}/80x24/0x0/00"
        | "window-change" => s!"{80 + req.payload}x24/0x0"
        | _ => "-"
      s!"{req.name}/{peer}/{if req.want then 1 else 0}/{detail}"
  | .answer peer b => s!"reply/{peer}/{if b then 99 else 100}"

def outcome : Option Outcome → String
  | some (.returned b) => if b then "yes" else "no"
  | some (.failed 4) | some (.failed 7) => "failed-TransportException"
  | some (.failed 5) => "failed-Exception"
  | some (.failed 6) => "failed-ProtocolViolationException"
  | some (.failed c) => s!"unexpected-error-{c}"
  | some .cancelled => "cancelled"
  | none => "waiting"

def caller (e : Env) (id : Nat) : String :=
  match (e.calls id).map Invocation.phase, e.results id with
  -- The closed protocol executor refuses a new submission with a transport
  -- error. A caller already waiting on a promise sees its completion.
  | some .submitted, some (.failed 5) | some .selected, some (.failed 5) => "failed-TransportException"
  | _, result => outcome result

def promise (e : Env) (id : Nat) : Option String := do
  let q ← e.calls id
  if q.phase = .admitted ∧ q.request.want then return outcome q.decision
  else none

def channel (s : Snapshot) (ch : Nat) : String :=
  let slot := match (s.bank ch).queue with
    | .free => "free"
    | .reserved t => if t.kind.program then "queued-start" else "queued"
    | .owed t => if t.kind.program then "owed-start" else "owed"
  let started := if (s.bank ch).winner.isSome then "started" else "idle"
  let exit := match s.env.exits ch with
    | some (.report 74) => "TERM-true-done"
    | some (.report id) => s!"status-{id}"
    | some .unknown => "unknown"
    | some .cancelled => "cancelled"
    | none => "waiting"
  s!"{slot}/{started}/{exit}"

def main : IO Unit := do
  for (name, ops) in scenarios ++ programPairs ++ races do
    let mut s : Snapshot := {}
    for (op, n) in ops do
      s := barrier (input { s with sent := [] } op n)
      let wire := String.intercalate "," (s.sent.map packet)
      let callers := String.intercalate "," ((List.range s.count).map (caller s.env))
      let decisions := String.intercalate "," ((List.range s.count).filterMap (promise s.env))
      let sessions := String.intercalate "," ((List.range s.env.next).map (channel s))
      let error := if s.writeError then "TransportException"
        else if s.env.protocolError && s.env.disconnected.isSome then "ProtocolViolationException"
        else "-"
      IO.println (String.intercalate "\t" [name, op, toString n, wire, callers, sessions, error, decisions])
