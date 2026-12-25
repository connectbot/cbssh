/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Project away callers and completion timing. The writer and the reply
  owner maintain different data structures, with a shared identity only
  in the specification. Track their agreement through each transition.
-/
import WireHistory

namespace SSH

structure Ledger where
  bank : Bank Spec
  next : Nat
  live : List Link
  queue : List Packet
  failure : Option Nat

def ledger (b : Bank Spec) (e : Env) : Ledger :=
  ⟨b, e.next, e.live, e.queue, e.writerFailure⟩

def Ledger.store (a : Ledger) (ch : Nat) (s : Spec) : Ledger :=
  { a with bank := put a.bank ch s }

def Ledger.push (a : Ledger) (p : Packet) : Ledger :=
  if a.failure.isSome then a else { a with queue := a.queue ++ [p] }

def Ledger.dispatch (a : Ledger) (l : Link) (id : Nat) (r : Request) : Ledger :=
  let ch := l.generation
  let packet := Packet.request ch l.peer id r
  let pending := Obligation.reserved ⟨id, kindOf r.name⟩
  let sent := a.push packet
  if r.want then sent.store ch { a.bank ch with queue := pending } else sent

def Ledger.write (a : Ledger) (p : Packet) (rest : List Packet) : Ledger :=
  let next := { a with queue := rest }
  match p with
  | .request ch _ _ r =>
      if r.want then next.store ch ((a.bank ch).step .write).1 else next
  | _ => next

inductive Change (a : Ledger) (seen : List Observation) : Ledger → Prop
  | idle : Change a seen a
  | open (n peer : Nat) (session : Bool) :
      Change a seen { a with
        next := a.next + 1
        bank := put a.bank a.next {}
        live := { generation := a.next, localId := n, peer, session } :: a.live }
  | localClose (ch : Nat) :
      Change a seen { a with live := a.live.map fun l =>
        if l.generation == ch then { l with sentClose := true } else l }
  | remoteClose (l : Link) (c : Nat) (mem : l ∈ a.live) :
      Change a seen { a with
        live := a.live.filter (·.localId != l.localId)
        bank := put a.bank l.generation ((a.bank l.generation).step (.abort c true)).1 }
  | dispatch (l : Link) (id : Nat) (r : Request) (mem : l ∈ a.live)
      (free : r.want = true → (a.bank l.generation).queue = .free) :
      Change a seen (a.dispatch l id r)
  | answer (peer : Nat) (b : Bool) : Change a seen (a.push (.answer peer b))
  | writing (p : Packet) (rest : List Packet) (enabled : a.failure = none)
      (head : a.queue = p :: rest) (output : .writing p ∈ seen) :
      Change a seen (a.write p rest)
  | fail (cause : Nat) : Change a seen { a with failure := some cause, queue := [] }
  | reply (ch : Nat) (b : Bool) :
      Change a seen (a.store ch ((a.bank ch).step (.reply b)).1)

/-- Only pre-disconnect states can still process packets. Every active step
    must refine the ledger, including those with no observable effects. -/
def tracks (w : Abstract) (t : Bank Spec × Tick) : Prop :=
  t.2.1.disconnected = none →
    w.env.disconnected = none ∧
    Change (ledger w.bank w.env) t.2.2 (ledger t.1 t.2.1)

theorem put_same (b : Bank α) (ch : Nat) : put b ch (b ch) = b := by
  funext i
  unfold put
  split <;> simp_all

end SSH
