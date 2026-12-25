/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Semantics of the acyclic JVM fragment used by the protocol kernels.
  An absent result is an interpreter failure. It cannot witness a normal
  return or an expected exceptional return. No SSH rules are used here.
-/
namespace VM

/-- Signed JVM values. Arguments are already representable at entry.
    Addition, subtraction and narrowing wrap even on invalid protocol inputs. -/
def int32 (n : Int) : Int := (n + 2147483648) % 4294967296 - 2147483648
def int64 (n : Int) : Int := (n + 9223372036854775808) % 18446744073709551616 - 9223372036854775808

inductive Field where
  | localRemaining | releasedLocal | initialSize | adjustmentThreshold | remoteRemaining
  | allocatedRequests | serial | kind
  | pending | selected | received
  | keyExchanges | caller | ready | disconnected | entriesByLocalRecipient | localRecipientByRemoteRecipient
  | outbound | inbound | outboundCipher | outboundMac | outboundEtm
  | inboundCipher | inboundMac | inboundEtm
  | sendAead | sendCipher | sendMac | sendEtm | receiveAead | receiveCipher | receiveMac | receiveEtm
  | sendSequenceNumber | receiveSequenceNumber
  deriving BEq, Repr

inductive Error where
  | ssh | state | cancelled
  deriving Repr

structure Entry where
  id : Nat
  number : Int
  peer : Option Int
  kind : Nat
  channel : Nat
  deriving Repr

inductive Word where
  | i (n : Int) | l (n : Int)
  | self | nil | obj (id : Nat)
  | queue (items : List Nat)
  | job (active : Bool) | thunk (ready : Bool) | boolean (value : Bool)
  | entry (value : Entry) | identity (value : Option Nat) | integer (value : Option Int)
  | localsMap (entries : List (Int × Nat)) | peersMap (entries : List (Int × Int))
  | collection (values : List Nat) | snapshot (values : List Nat)
  | string | fresh (kind : Error) | exception (kind : Error)
  | ignored | unset
  deriving Repr

def ref : Option Nat → Word
  | some n => .obj n
  | none => .nil

def bit (b : Bool) : Word := .i (if b then 1 else 0)

inductive Target where
  | destroyAead | destroyCipher | destroyMac
  | enableSendAead | enableReceiveAead | enableSendEncryption | enableReceiveEncryption
  | installOutbound | installInbound | enableSendCompression | enableReceiveCompression
  | resetSendSequenceNumber | resetReceiveSequenceNumber | completeKex
  | complete | removeFirst | isActive | invokeReady | ensureActive
  | putLocal | putPeer | setPeer | removeLocal | removePeer | clearLocals | clearPeers | copyValues
  deriving Repr

inductive Effect where
  | put (key : Field) (value : Word)
  | call (method : Target) (args : List Word)
  deriving Repr

inductive Exit where
  | returns (result : Word) | done | raises (kind : Error)
  deriving Repr

structure Outcome where
  exit : Exit
  effects : List Effect := []
  deriving Repr

abbrev Heap := List (Field × Word)

inductive Test where
  | eq | ne | lt | gt | ge | le
  deriving Repr

inductive Cast where
  | map | number | boolean | iterable | deferred
  deriving Repr

inductive Op where
  | load (idx : Nat) | store (idx : Nat)
  | push (x : Word) | pop | dup | nop
  | get (field : Field) | put (field : Field)
  | i2l | l2i | iadd | isub | ladd | lsub | lcmp | minLong
  | zero (test : Test) (skip : Nat) | cmp (test : Test) (skip : Nat)
  | ifNull (sense : Bool) (skip : Nat) | same (sense : Bool) (skip : Nat)
  | goto (skip : Nat)
  | check | cast (kind : Cast) | concat (count : Nat) | init (kind : Error)
  | size | getAt | removeFirst | complete
  | box | unbox | unboxBool | active | invokeReady | ensureActive | toString
  | localNumber | peerNumber | channel | kind | setPeer
  | mapGet | mapPut | mapRemove | mapClear | values | toList
  | call (method : Target) (count : Nat)
  | ireturn | lreturn | areturn | returnVoid | athrow
  deriving Repr

structure Frame where
  locals : List Word
  fields : Heap
  stack : List Word := []
  log : List Effect := []

def nonnull : Word → Option Bool
  | .nil => some false
  | .identity n => some n.isSome
  | .integer n => some n.isSome
  | .job _ | .thunk _ | .boolean _ | .entry _ | .localsMap _ | .peersMap _
  | .collection _ | .snapshot _
  | .obj _ | .self | .queue _ | .string | .exception _ => some true
  | _ => none

def compareInt (a b : Int) : Int := if a < b then -1 else if a = b then 0 else 1

def test (t : Test) (x y : Int) : Bool :=
  match t with
  | .eq => decide (x = y)
  | .ne => decide (x ≠ y)
  | .lt => decide (x < y)
  | .gt => decide (x > y)
  | .ge => decide (x ≥ y)
  | .le => decide (x ≤ y)

/-- Effects are recorded at the invocation, in JVM evaluation order.
    Calls to external providers assume normal return. The only use of the
    deferred's Boolean is POP. Its value must never influence execution. -/
def step (s : Frame) (op : Op) : Option Frame :=
  match op, s.stack with
  | .load i, st => do
      let v ← s.locals[i]?
      if let .unset := v then none else some { s with stack := v :: st }
  | .store i, v :: st =>
      if i < s.locals.length then some { s with locals := s.locals.set i v, stack := st } else none
  | .push v, st => some { s with stack := v :: st }
  | .nop, _ => some s
  | .pop, _ :: st => some { s with stack := st }
  | .dup, x :: st => some { s with stack := x :: x :: st }
  | .get field, .self :: st => do
      let v ← s.fields.lookup field
      some { s with stack := v :: st }
  | .put field, v :: .self :: st =>
      some { s with fields := (field, v) :: s.fields, stack := st, log := s.log ++ [.put field v] }
  | .i2l, .i n :: st => some { s with stack := .l n :: st }
  | .l2i, .l n :: st => some { s with stack := .i (int32 n) :: st }
  | .iadd, .i b :: .i a :: st => some { s with stack := .i (int32 (a + b)) :: st }
  | .isub, .i b :: .i a :: st => some { s with stack := .i (int32 (a - b)) :: st }
  | .ladd, .l b :: .l a :: st => some { s with stack := .l (int64 (a + b)) :: st }
  | .lsub, .l b :: .l a :: st => some { s with stack := .l (int64 (a - b)) :: st }
  | .lcmp, .l b :: .l a :: st => some { s with stack := .i (compareInt a b) :: st }
  | .minLong, .l b :: .l a :: st => some { s with stack := .l (min a b) :: st }
  | .check, .string :: v :: st => do
      if ← nonnull v then some { s with stack := st } else none
  | .cast .deferred, .obj _ :: _
  | .cast .map, .localsMap _ :: _ | .cast .map, .peersMap _ :: _
  | .cast .number, .integer _ :: _ | .cast .boolean, .boolean _ :: _
  | .cast .iterable, .collection _ :: _
  | .toString, .string :: _ => some s
  | .box, .i n :: st => some { s with stack := .integer (some n) :: st }
  | .unboxBool, .boolean b :: st => some { s with stack := bit b :: st }
  | .active, .job b :: st =>
      some { s with stack := bit b :: st, log := s.log ++ [.call .isActive [.job b]] }
  | .invokeReady, .thunk b :: st =>
      some { s with stack := .boolean b :: st, log := s.log ++ [.call .invokeReady [.thunk b]] }
  | .localNumber, .entry e :: st => some { s with stack := .i e.number :: st }
  | .peerNumber, .entry e :: st => some { s with stack := .integer e.peer :: st }
  | .channel, .entry e :: st => some { s with stack := .obj e.channel :: st }
  | .kind, .entry e :: st => some { s with stack := .obj e.kind :: st }
  | .setPeer, .integer (some n) :: .entry e :: st =>
      some { s with stack := st, log := s.log ++ [.call .setPeer [.obj e.id, .i n]] }
  | .mapGet, .integer (some k) :: .localsMap xs :: st =>
      some { s with stack := .identity (xs.lookup k) :: st }
  | .mapGet, .integer (some k) :: .peersMap xs :: st =>
      some { s with stack := .integer (xs.lookup k) :: st }
  | .mapPut, .entry e :: .integer (some k) :: .localsMap xs :: st =>
      some { s with
        stack := .ignored :: st,
        log := s.log ++ [.call .putLocal [.i k, .obj e.id]],
        fields := (.entriesByLocalRecipient, .localsMap ((k, e.id) :: xs.filter (·.1 != k))) :: s.fields }
  | .mapPut, .integer (some v) :: .integer (some k) :: .peersMap xs :: st =>
      some { s with
        stack := .ignored :: st,
        log := s.log ++ [.call .putPeer [.i k, .i v]],
        fields := (.localRecipientByRemoteRecipient, .peersMap ((k, v) :: xs.filter (·.1 != k))) :: s.fields }
  | .mapRemove, .integer (some k) :: .localsMap xs :: st =>
      some { s with
        stack := .identity (xs.lookup k) :: st,
        log := s.log ++ [.call .removeLocal [.i k]],
        fields := (.entriesByLocalRecipient, .localsMap (xs.filter (·.1 != k))) :: s.fields }
  | .mapRemove, .integer (some k) :: .peersMap xs :: st =>
      some { s with
        stack := .integer (xs.lookup k) :: st,
        log := s.log ++ [.call .removePeer [.i k]],
        fields := (.localRecipientByRemoteRecipient, .peersMap (xs.filter (·.1 != k))) :: s.fields }
  | .values, .localsMap xs :: st => some { s with stack := .collection (xs.map Prod.snd) :: st }
  | .toList, .collection xs :: st =>
      some { s with stack := .snapshot xs :: st, log := s.log ++ [.call .copyValues [.snapshot xs]] }
  | .mapClear, .localsMap _ :: st =>
      some { s with
        stack := st,
        log := s.log ++ [.call .clearLocals []],
        fields := (.entriesByLocalRecipient, .localsMap []) :: s.fields }
  | .mapClear, .peersMap _ :: st =>
      some { s with
        stack := st,
        log := s.log ++ [.call .clearPeers []],
        fields := (.localRecipientByRemoteRecipient, .peersMap []) :: s.fields }
  | .concat n, st =>
      if n ≤ st.length then some { s with stack := .string :: st.drop n } else none
  | .init .ssh, .nil :: .i 2 :: .nil :: .string :: .fresh .ssh :: .fresh .ssh :: st =>
      some { s with stack := .exception .ssh :: st }
  | .init .state, .string :: .fresh .state :: .fresh .state :: st =>
      some { s with stack := .exception .state :: st }
  | .size, .queue xs :: st => some { s with stack := .i xs.length :: st }
  | .removeFirst, .queue (x :: xs) :: st =>
      some { s with
        fields := (.pending, .queue xs) :: s.fields,
        stack := .obj x :: st,
        log := s.log ++ [.call .removeFirst [.obj x]] }
  | .complete, payload :: .obj n :: st =>
      some { s with stack := .ignored :: st, log := s.log ++ [.call .complete [.obj n, payload]] }
  | .call f count, st => do
      let args := (st.take count).reverse
      let receiver ← args.head?
      if args.length = count && (← nonnull receiver) then
        some { s with stack := st.drop count, log := s.log ++ [.call f args] }
      else none
  | _, _ => none

/-- One unit of fuel per instruction. The decoder rejects backward jumps.
    Missing frames, bad operands and falling off the end are stuck. -/
def run : Nat → List Op → Frame → Option Outcome
  | 0, _, _ | _, [], _ => none
  | fuel + 1, op :: rest, s =>
    match op, s.stack with
    | .returnVoid, [] => some ⟨.done, s.log⟩
    | .ireturn, [.i i] => some ⟨.returns (.i i), s.log⟩
    | .lreturn, [.l i] => some ⟨.returns (.l i), s.log⟩
    | .areturn, [x] => if (nonnull x).isSome then some ⟨.returns x, s.log⟩ else none
    | .athrow, [.exception e] => some ⟨.raises e, s.log⟩
    | .goto n, _ => run fuel (rest.drop n) s
    | .zero t n, .i i :: st =>
        if test t i 0 then run fuel (rest.drop n) { s with stack := st }
        else run fuel rest { s with stack := st }
    | .cmp t n, .i y :: .i x :: st =>
        if test t x y then run fuel (rest.drop n) { s with stack := st }
        else run fuel rest { s with stack := st }
    | .ifNull sense n, v :: st => do
        let b ← nonnull v
        if b != sense then run fuel (rest.drop n) { s with stack := st }
        else run fuel rest { s with stack := st }
    | .unbox, .integer value :: st => do
        let n ← value
        run fuel rest { s with stack := .i n :: st }
    | .getAt, .i i :: .queue xs :: st =>
        if i < 0 then none else do
          let x ← xs[i.toNat]?
          run fuel rest { s with stack := .obj x :: st }
    | .ensureActive, .job b :: st =>
        let log := s.log ++ [.call .ensureActive [.job b]]
        if b then run fuel rest { s with stack := st, log := log }
        else some ⟨.raises .cancelled, log⟩
    | .same sense n, .entry y :: .identity x :: st =>
        if (decide (x = some y.id)) == sense then run fuel (rest.drop n) { s with stack := st }
        else run fuel rest { s with stack := st }
    | .same sense n, .obj y :: .obj x :: st =>
        if (decide (x = y)) == sense then run fuel (rest.drop n) { s with stack := st }
        else run fuel rest { s with stack := st }
    | _, _ => do run fuel rest (← step s op)

def invoke (ops : List Op) (fields : Heap) (args : List Word) :=
  run ops.length ops ⟨args ++ List.replicate (8 - args.length) .unset, fields, [], []⟩

end VM
