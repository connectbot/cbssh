/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  SSH transport key changes. Reference IDs stand for opaque, separately
  owned provider objects. Destruction is an ordered call, not a claim that
  the provider or JVM erased all copies of a secret.
-/
import Semantics

namespace VM.Keys

inductive Side where | send | receive
inductive Material where
  | aead (id : Nat)
  | pair (cipher mac : Nat) (etm : Bool)

structure Context where
  io : Nat
  pending : Nat
  writer : Nat
  compressor : Option Nat
  immediate : Bool
  strict : Bool

def bySide {α : Type} (d : Side) (outbound inbound : α) : α :=
  match d with | .send => outbound | .receive => inbound

def transfer (d : Side) (io : Nat) : Material → Outcome
  | .aead a => finished [
    .call (bySide d .enableSendAead .enableReceiveAead) [.obj io, .obj a],
    .put (bySide d .outbound .inbound) .nil]
  | .pair c m etm => finished [
    .call (bySide d .enableSendEncryption .enableReceiveEncryption) [.obj io, .obj c, .obj m, bit etm],
    .put (bySide d .outboundCipher .inboundCipher) .nil, .put (bySide d .outboundMac .inboundMac) .nil]

def installAead (d : Side) (io : Nat) : Option Nat → Outcome
  | some a => transfer d io (.aead a)
  | none => rejected

def installPair (d : Side) (io : Nat) (etm : Bool) : Option Nat → Option Nat → Outcome
  | some c, some m => transfer d io (.pair c m etm)
  | _, _ => rejected

def destroy (method : Target) : Option Nat → List Effect
  | none => []
  | some x => [.call method [.obj x]]

def retire (method : Target) (slot : Field) (value : Option Nat) : List Effect :=
  destroy method value ++ [.put slot .nil]

def discardAead (outbound inbound : Option Nat) := finished (
  retire .destroyAead .outbound outbound ++ retire .destroyAead .inbound inbound)

def discardPair (oc om ic im : Option Nat) := finished (
  retire .destroyCipher .outboundCipher oc ++ retire .destroyMac .outboundMac om ++
  retire .destroyCipher .inboundCipher ic ++ retire .destroyMac .inboundMac im)

/-- The inactive family is cleared even when the preceding epoch used
    the same mode. Each non-null outgoing provider is destroyed once. -/
def replace (d : Side) (a c m : Option Nat) (next : Material) : Outcome :=
  let aead := bySide d Field.sendAead .receiveAead
  let cipher := bySide d Field.sendCipher .receiveCipher
  let mac := bySide d Field.sendMac .receiveMac
  let etm := bySide d Field.sendEtm .receiveEtm
  match next with
  | .aead x => finished (
      retire .destroyCipher cipher c ++ retire .destroyMac mac m ++ [.put etm (bit false)] ++
      destroy .destroyAead a ++ [.put aead (.obj x)])
  | .pair x y mode => finished (
      retire .destroyAead aead a ++ destroy .destroyCipher c ++ destroy .destroyMac m ++
      [.put cipher (.obj x), .put mac (.obj y), .put etm (bit mode)])

def reset (d : Side) := finished [.put (bySide d .sendSequenceNumber .receiveSequenceNumber) (.l 0)]

def callback (d : Side) (ctx : Context) : Outcome := finished (
    [.call (bySide d .installOutbound .installInbound) [.obj ctx.pending, .obj ctx.io],
     .call (bySide d .enableSendCompression .enableReceiveCompression)
       [.obj ctx.io, ref ctx.compressor, bit ctx.immediate]] ++
    (if ctx.strict then [.call (bySide d .resetSendSequenceNumber .resetReceiveSequenceNumber) [.obj ctx.io]]
      else []) ++ bySide d [.call .completeKex [.obj ctx.writer]] [])

/-- A directional epoch projection. The peer and local switches can be
    interleaved independently. Their actual timing is a driver obligation. -/
structure Direction where
  active : Option Material
  generation : Nat

structure Epochs where
  outbound : Direction
  inbound : Direction
  holds : Int

def selected (s : Epochs) (d : Side) : Direction := bySide d s.outbound s.inbound

def providers : Option Material → Option Nat × Option Nat × Option Nat
  | none => (none, none, none)
  | some (.aead x) => (some x, none, none)
  | some (.pair x y _) => (none, some x, some y)

inductive Input where
  | beginKex
  | switch (side : Side) (material : Material) (ctx : Context)

def valid (s : Epochs) :=
  0 ≤ s.holds ∧ s.holds ≤ 2147483647 ∧
  s.inbound.generation ≤ s.outbound.generation + s.holds.toNat

def allowed (s : Epochs) : Input → Prop
  | .beginKex => s.holds < 2147483647
  | .switch .send _ _ => 0 < s.holds
  | .switch .receive _ _ => s.inbound.generation < s.outbound.generation + s.holds.toNat

def advance (s : Epochs) (i : Input) (o : Outcome) : Epochs :=
  -- Only a successful switch can transfer ownership. Read the final depth
  -- from the gate store, which is the last effect of a send callback.
  let depth := match o.effects.getLast? with
    | some (.put .keyExchanges (.i n)) => n
    | _ => s.holds
  match i, o.exit with
  | .beginKex, .done => { s with holds := depth }
  | .switch .send k _, .done => { s with holds := depth, outbound := ⟨some k, s.outbound.generation + 1⟩ }
  | .switch .receive k _, .done => { s with inbound := ⟨some k, s.inbound.generation + 1⟩ }
  | _, _ => s

/-- Flatten a successful switch in invocation order. Both the external
    calls and the stores performed inside their checked bodies are visible. -/
def switchLog (s : Epochs) (d : Side) (k : Material) (ctx : Context) : List Effect :=
  let (a, c, m) := providers (selected s d).active
  let move := (transfer d ctx.io k).effects
  let outer := (callback d ctx).effects
  outer.take 1 ++ move.take 1 ++ (replace d a c m k).effects ++ move.drop 1 ++
    (outer.drop 1).take 1 ++
    (if ctx.strict then (outer.drop 2).take 1 ++ (reset d).effects else []) ++
    bySide d [.call .completeKex [.obj ctx.writer], .put .keyExchanges (.i (s.holds - 1))] []

def spec (s : Epochs) : Input → Outcome
  | .beginKex => finished [.put .keyExchanges (.i (s.holds + 1))]
  | .switch d k ctx => finished (switchLog s d k ctx)

theorem sendDepth (s : Epochs) (k : Material) (ctx : Context) :
    (switchLog s .send k ctx).getLast? = some (.put .keyExchanges (.i (s.holds - 1))) := by
  simp [switchLog, bySide, List.getLast?_append]

theorem preserves (s : Epochs) (i : Input) (h : valid s) (enabled : allowed s i) :
    valid (advance s i (spec s i)) := by
  unfold valid at *
  cases i with
  | beginKex =>
    simp only [allowed] at enabled
    simp [advance, spec, finished]
    bounds
  | switch d k ctx =>
    cases d <;> simp only [allowed] at enabled <;>
      simp only [advance, spec, finished, sendDepth] <;> bounds

theorem overlap (s : Epochs) (k : Material) (ctx : Context) (h : s.holds > 1) :
    0 < (advance s (.switch .send k ctx) (spec s (.switch .send k ctx))).holds := by
  simp only [advance, spec, finished, sendDepth]
  bounds

end VM.Keys
