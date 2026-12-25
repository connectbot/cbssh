/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Request interface of a single established SSH channel. This file deliberately
  imports neither the interpreter nor the extracted implementation.
-/
namespace SSH

/-- Only these three names compete for the single program start in RFC 4254 §6.5.
    Every other name and its payload may be carried unchanged by the caller. -/
inductive Kind where
  | exec | shell | subsystem | other
  deriving DecidableEq, Repr

def kindOf (name : String) : Kind :=
  if name = "exec" then .exec else if name = "shell" then .shell else
  if name = "subsystem" then .subsystem else .other

def Kind.program : Kind → Bool
  | .other => false
  | _ => true

/-- A fresh deferred is the identity of a reply-bearing request. The Nat is
    opaque, has no upper bound and is never sent on the wire. -/
structure Ticket where
  id : Nat
  kind : Kind
  deriving Repr

/-- CBSSH uses a one-element FIFO per channel (§4). Only the writer can turn a
    reservation into a request on which a response is legal (§5.4). -/
inductive Obligation where
  | free
  | reserved (ticket : Ticket)
  | owed (ticket : Ticket)
  deriving Repr

structure Spec where
  queue : Obligation := .free
  /-- The identity of the program accepted by the peer, even if no caller stayed. -/
  winner : Option Nat := none
  deriving Repr

/-- The identity that a reply may claim at arrival or at buffered dispatch. -/
def Spec.issuedOwner (s : Spec) : Option Nat :=
  match s.queue with
  | .owed t => some t.id
  | _ => none

inductive Command where
  | offer (kind : Kind) (promise : Option Nat)
  | write
  | reply (success : Bool)
  | abort (cause : Nat) (peerClose : Bool := false)
  /-- Results of decoding a peer request. Some means an exit-status or
      exit-signal with arbitrary contents. Other channel types have no sink. -/
  | incoming (wantReply session : Bool) (report : Option Nat)
  deriving Repr

inductive Decision where
  | enqueue
  | refuse
  | none
  | resolve (id : Nat) (success : Bool)
  | fail (id cause : Nat)
  | unexpected
  | respond (deliver : Option Nat) (answer : Option Bool)
  deriving Repr

def Spec.step (s : Spec) : Command → Spec × Decision
  | .offer kind none =>
      (s, if kind.program then .refuse else .enqueue)
  | .offer kind (some id) =>
      match s.queue with
      | .free =>
          if kind.program && s.winner.isSome then (s, .refuse)
          else ({ s with queue := .reserved ⟨id, kind⟩ }, .enqueue)
      | _ => (s, .refuse)
  | .write =>
      match s.queue with
      | .reserved t => ({ s with queue := .owed t }, .none)
      | _ => (s, .none)
  | .reply success =>
      match s.queue with
      | .owed t =>
          let winner := if success && t.kind.program then some t.id else s.winner
          (⟨.free, winner⟩, .resolve t.id success)
      | _ => (s, .unexpected)
  | .abort cause _ =>
      match s.queue with
      | .free => (s, .none)
      | .reserved t | .owed t => ({ s with queue := .free }, .fail t.id cause)
  | .incoming want session report =>
      let delivery := if session then report else none
      (s, .respond delivery (if want then some delivery.isSome else none))

end SSH
