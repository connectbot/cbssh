/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Executable semantics of the small acyclic JVM fragment used by the request
  methods. Invalid instructions, unsupported operands or falling off the end
  give no result. The simulation requires a result for *every* legal input.
-/
import ChannelSpec

namespace SSH.Jvm

inductive Word where
  | self | nil | sink | label | uninitialized
  | bit (b : Bool)
  | boxed (b : Bool)
  | text (kind : Kind)
  /-- Only two channel references can enter the guard. Mark each reference
      by whether it denotes the original caller's session. -/
  | channel (original : Bool) (isOpen : Bool)
  | promise (id : Nat)
  | cause (id : Nat)
  | report (id : Nat)
  /-- We only permit discarding the boolean returned by complete. -/
  | ignored
  deriving Repr

structure Fields where
  pending : Option Nat := none
  issued : Bool := false
  starting : Bool := false
  started : Bool := false
  deriving Repr

inductive Field where
  | pending | issued | starting | started

inductive Op where
  | load (index : Nat)
  | store (index : Nat)
  | push (word : Word)
  | pop | dup
  | getfield (field : Field)
  | putfield (field : Field)
  | ifeq (skip : Nat)
  | ifne (skip : Nat)
  | ifnull (skip : Nat)
  | ifnonnull (skip : Nat)
  | if_acmpeq (skip : Nat)
  | if_acmpne (skip : Nat)
  | goto (skip : Nat)
  | superInit | check | equal | box | complete | fail | isOpen
  | ireturn | areturn | voidReturn

structure Programs where
  init : List Op
  inspect : List Op
  issuedOwner : List Op
  admit : List Op
  writing : List Op
  reply : List Op
  abort : List Op
  current : List Op
  incoming : List Op

/-- Record the receiver, argument and heap *at the point* of every external
    completion. An implementation completing before retiring the slot fails. -/
structure Call where
  fields : Fields
  receiver : Word
  argument : Word
  exceptional : Bool
  deriving Repr

structure Result where
  fields : Fields
  value : Option Word
  calls : List Call
  deriving Repr

structure Frame where
  fields : Fields
  locals : List Word
  stack : List Word := []
  calls : List Call := []

def reference (someValue : Nat → Word) : Option Nat → Word
  | some v => someValue v
  | none => .nil

def read (f : Fields) : Field → Word
  | .pending => reference .promise f.pending
  | .issued => .bit f.issued
  | .starting => .bit f.starting
  | .started => .bit f.started

def write (f : Fields) : Field → Word → Option Fields
  | .pending, .nil => some { f with pending := none }
  | .pending, .promise id => some { f with pending := some id }
  | .issued, .bit b => some { f with issued := b }
  | .starting, .bit b => some { f with starting := b }
  | .started, .bit b => some { f with started := b }
  | _, _ => none

def isNull : Word → Option Bool
  | .uninitialized | .ignored | .bit _ => none
  | .nil => some true
  | _ => some false

def canComplete : Word → Word → Bool
  | .promise _, .boxed _ | .sink, .report _ => true
  | _, _ => false

def step (s : Frame) (op : Op) : Option (Frame × Nat) :=
  match op, s.stack with
  | .load i, stack => do
      let x ← s.locals[i]?
      if let .uninitialized := x then none else
      return ({ s with stack := x :: stack }, 0)
  | .store _, .ignored :: _ => none
  | .store i, x :: stack =>
      if i < s.locals.length then some ({ s with locals := s.locals.set i x, stack := stack }, 0)
      else none
  | .push x, stack => some ({ s with stack := x :: stack }, 0)
  | .pop, _ :: stack => some ({ s with stack := stack }, 0)
  | .dup, .ignored :: _ => none
  | .dup, x :: stack => some ({ s with stack := x :: x :: stack }, 0)
  | .getfield f, .self :: stack =>
      some ({ s with stack := read s.fields f :: stack }, 0)
  | .putfield f, x :: .self :: stack => do
      let fields ← write s.fields f x
      return ({ s with fields, stack := stack }, 0)
  | .ifeq n, .bit b :: stack => some ({ s with stack }, if b then 0 else n)
  | .ifne n, .bit b :: stack => some ({ s with stack }, if b then n else 0)
  | .ifnull n, x :: stack => do return ({ s with stack }, if ← isNull x then n else 0)
  | .ifnonnull n, x :: stack => do return ({ s with stack }, if ← isNull x then 0 else n)
  | .if_acmpeq n, .channel a _ :: .channel b _ :: stack =>
      some ({ s with stack }, if a = b then n else 0)
  | .if_acmpne n, .channel a _ :: .channel b _ :: stack =>
      some ({ s with stack }, if a = b then 0 else n)
  | .isOpen, .channel _ b :: stack => some ({ s with stack := .bit b :: stack }, 0)
  | .goto n, _ => some (s, n)
  | .superInit, .self :: stack => some ({ s with stack }, 0)
  | .check, .label :: x :: stack => do
      if ← isNull x then none else some ({ s with stack }, 0)
  | .equal, .text y :: .text x :: stack =>
      some ({ s with stack := .bit (decide (x = y)) :: stack }, 0)
  | .box, .bit b :: stack => some ({ s with stack := .boxed b :: stack }, 0)
  | .complete, x :: dest :: stack =>
      if canComplete dest x then
        some ({ s with
          stack := .ignored :: stack,
          calls := s.calls ++ [⟨s.fields, dest, x, false⟩] }, 0)
      else none
  | .fail, .cause c :: .promise id :: stack =>
      some ({ s with
        stack := .ignored :: stack,
        calls := s.calls ++ [⟨s.fields, .promise id, .cause c, true⟩] }, 0)
  | _, _ => none

/-- Each instruction consumes at least its own cell. Branches only go forward.
    The counter bounds one method invocation, never the number of events. -/
def run : Nat → List Op → Frame → Option Result
  | 0, _, _ | _, [], _ => none
  | _ + 1, .voidReturn :: _, s =>
      match s.stack with
      | [] => some ⟨s.fields, none, s.calls⟩
      | _ => none
  | _ + 1, .ireturn :: _, s =>
      match s.stack with
      | [.bit b] => some ⟨s.fields, some (.bit b), s.calls⟩
      | _ => none
  | _ + 1, .areturn :: _, s =>
      match s.stack with
      | [x] => if (isNull x).isSome then some ⟨s.fields, some x, s.calls⟩ else none
      | _ => none
  | fuel + 1, op :: rest, s => do
      let (next, skip) ← step s op
      run fuel (rest.drop skip) next

def invoke (ops : List Op) (f : Fields) (args : List Word) : Option Result :=
  run ops.length ops { fields := f, locals := args ++ List.replicate (4 - args.length) .uninitialized }

def currentSession (p : Programs) (same active ready : Bool) :=
  invoke p.current {} [.channel true active, .channel same ready]

/-- The packet handler checks the slot before allocating a close exception. -/
def guardedAbort (p : Programs) (f : Fields) (cause : Nat) : Option Result := do
  let r ← invoke p.inspect f [.self]
  match r.value, r.calls with
  | some (.bit false), [] => return ⟨r.fields, none, []⟩
  | some (.bit true), [] => invoke p.abort r.fields [.self, .cause cause]
  | _, _ => none

def execute (p : Programs) (f : Fields) : Command → Option Result
  | .offer k id => invoke p.admit f [.self, .text k, reference .promise id]
  | .write => invoke p.writing f [.self]
  | .reply b => invoke p.reply f [.self, .bit b]
  | .abort c false => invoke p.abort f [.self, .cause c]
  | .abort c true => guardedAbort p f c
  | .incoming want session report =>
      invoke p.incoming f [.bit want, if session then .sink else .nil, reference .report report]

end SSH.Jvm
