/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import Compiled
import KeysSpec

namespace VM.Keys

set_option maxRecDepth 8192
set_option maxHeartbeats 1800000

def aead (d : Side) (io : Nat) (x : Option Nat) :=
  invoke (bySide d Compiled.aead_installOutbound Compiled.aead_installInbound)
    [(bySide d .outbound .inbound, ref x)] [.self, .obj io]

def pair (d : Side) (io : Nat) (etm : Bool) (c m : Option Nat) :=
  invoke (bySide d Compiled.pair_installOutbound Compiled.pair_installInbound)
    [(bySide d .outboundCipher .inboundCipher, ref c), (bySide d .outboundMac .inboundMac, ref m),
     (bySide d .outboundEtm .inboundEtm, bit etm)] [.self, .obj io]

theorem aeadInstall (d : Side) (io : Nat) (x : Option Nat) :
    aead d io x = some (installAead d io x) := by
  cases d <;> cases x <;> rfl

theorem pairInstall (d : Side) (io : Nat) (etm : Bool) (c m : Option Nat) :
    pair d io etm c m = some (installPair d io etm c m) := by
  cases d <;> cases c <;> cases m <;> rfl

theorem aeadDestroy (outbound inbound : Option Nat) :
    invoke Compiled.aead_destroy [(.outbound, ref outbound), (.inbound, ref inbound)] [.self] =
      some (discardAead outbound inbound) := by
  cases outbound <;> cases inbound <;> rfl

theorem pairDestroy (oc om ic im : Option Nat) :
    invoke Compiled.pair_destroy [(.outboundCipher, ref oc), (.outboundMac, ref om),
      (.inboundCipher, ref ic), (.inboundMac, ref im)] [.self] =
      some (discardPair oc om ic im) := by
  cases oc <;> cases om <;> cases ic <;> cases im <;> rfl

def enable (d : Side) (a c m : Option Nat) (k : Material) :=
  let fields : Heap := [(bySide d .sendAead .receiveAead, ref a),
    (bySide d .sendCipher .receiveCipher, ref c), (bySide d .sendMac .receiveMac, ref m)]
  match k with
  | .aead x => invoke (bySide d Compiled.enableSendAead Compiled.enableReceiveAead)
      fields [.self, .obj x]
  | .pair x y mode => invoke (bySide d Compiled.enableSendEncryption Compiled.enableReceiveEncryption)
      fields [.self, .obj x, .obj y, bit mode]

theorem enableAead (d : Side) (a c m : Option Nat) (x : Nat) :
    enable d a c m (.aead x) = some (replace d a c m (.aead x)) := by
  cases d <;> cases a <;> cases c <;> cases m <;> rfl

theorem enablePair (d : Side) (a c m : Option Nat) (x y : Nat) (mode : Bool) :
    enable d a c m (.pair x y mode) = some (replace d a c m (.pair x y mode)) := by
  cases d <;> cases a <;> cases c <;> cases m <;> rfl

def sequenceReset (d : Side) :=
  invoke (bySide d Compiled.resetSendSequenceNumber Compiled.resetReceiveSequenceNumber) [] [.self]

theorem resetSequence (d : Side) : sequenceReset d = some (reset d) := by cases d <;> rfl

def outer (d : Side) (ctx : Context) :=
  let args : List Word := [Word.obj ctx.io, .obj ctx.pending, ref ctx.compressor, bit ctx.immediate, bit ctx.strict]
  match d with
  | .send => invoke Compiled.installOutboundKeys [] (args ++ [Word.obj ctx.writer])
  | .receive => invoke Compiled.installInboundKeys [] args

theorem installKeys (d : Side) (ctx : Context) : outer d ctx = some (callback d ctx) := by
  rcases ctx with ⟨_, _, _, compressor, _, strict⟩
  cases d <;> cases compressor <;> cases strict <;> rfl

end VM.Keys
