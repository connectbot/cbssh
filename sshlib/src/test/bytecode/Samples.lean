/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Ground test data only. The independent runtime driver uses real objects.
-/
import Bytecode

namespace VM.Sample

structure Input where
  fields : Heap
  args : List Word

def member (fields : Heap) (args : List Word := []) : Input := ⟨fields, .self :: args⟩
def present (flag : Int) (id : Nat) : Word := if flag == 0 then .nil else .obj id
def queue : Word := .queue [1, 2, 3]
def caller (active : Int) : Word := if active < 0 then .nil else .job (active == 1)
def entry (peer : Int) : Entry := ⟨1, 10, if peer == 0 then none else some 20, 0, 4⟩
def index (closed owner remote : Int) : Heap :=
  [(.disconnected, .i closed),
   (.entriesByLocalRecipient, .localsMap (if owner == 0 then [] else [(10, owner.toNat)])),
   (.localRecipientByRemoteRecipient, .peersMap
      (if remote == 0 then [] else [(20, if remote == 1 then 10 else 11)]))]

def aead (a b : Int) : Heap := [(.outbound, present a 1), (.inbound, present b 2)]
def cipher (a b c d etm : Int) : Heap := [
  (.outboundCipher, present a 1), (.outboundMac, present b 2), (.outboundEtm, .i etm),
  (.inboundCipher, present c 3), (.inboundMac, present d 4), (.inboundEtm, .i etm)]
def transport (a c m : Int) : Heap := [
  (.sendAead, present a 1), (.sendCipher, present c 2), (.sendMac, present m 3), (.sendEtm, .i 1),
  (.receiveAead, present a 4), (.receiveCipher, present c 5), (.receiveMac, present m 6), (.receiveEtm, .i 1)]

def input : String → List Int → Option Input
  | "consumeLocal", [x, n] => some (member [(.localRemaining, .l x)] [.i n])
  | "releaseLocal", [l, t, x, h, n] => some (member [
      (.initialSize, .i l), (.adjustmentThreshold, .i t), (.localRemaining, .l x), (.releasedLocal, .i h)] [.i n])
  | "adjustRemote", [x, n] => some (member [(.remoteRemaining, .l x)] [.l n])
  | "consumeRemote", [x, n] => some (member [(.remoteRemaining, .l x)] [.i n])
  | "sendChunkSize", [x, n, m] => some (member [(.remoteRemaining, .l x)] [.i n, .i m])
  | "boundRemotePacketSize", [x] => some ⟨[], [.l x]⟩
  | "exhausted", [x] | "allocate", [x] => some (member [(.allocatedRequests, .l x)])
  | "getId", [x] => some (member [(.serial, .l x)])
  | "accepts", [x, y] => some (member [(.kind, present x x.toNat)] [present y y.toNat])
  | "getHasCapacity", [n] => some (member [(.pending, .queue (List.range n.toNat))])
  | "getHasReply", [x] => some (member [(.received, .i x)])
  | "writing", [n, id] => some (member [(.pending, queue), (.selected, .i n)] [.obj id.toNat])
  | "receiveReply", [s, r] => some (member [(.selected, .i s), (.received, .i r)])
  | "settle", [s, r, p] =>
      some (member [(.pending, queue), (.selected, .i s), (.received, .i r)] [present p 5])
  | "aead_installOutbound", [a, b] | "aead_installInbound", [a, b] =>
      some (member (aead a b) [.obj 9])
  | "aead_destroy", [a, b] => some (member (aead a b))
  | "pair_installOutbound", [a, b, t] => some (member (cipher a b 1 1 t) [.obj 9])
  | "pair_installInbound", [a, b, t] => some (member (cipher 1 1 a b t) [.obj 9])
  | "pair_destroy", [a, b, c, d] => some (member (cipher a b c d 0))
  | "installOutboundKeys", [compressor, immediate, strict] =>
      some ⟨[], [.obj 9, .obj 8, present compressor 7, .i immediate, .i strict, .obj 6]⟩
  | "installInboundKeys", [compressor, immediate, strict] =>
      some ⟨[], [.obj 9, .obj 8, present compressor 7, .i immediate, .i strict]⟩
  | "enableSendEncryption", [a, c, m, t] | "enableReceiveEncryption", [a, c, m, t] =>
      some (member (transport a c m) [.obj 7, .obj 8, .i t])
  | "enableSendAead", [a, c, m, _] | "enableReceiveAead", [a, c, m, _] =>
      some (member (transport a c m) [.obj 7])
  | "resetSendSequenceNumber", [n] | "resetReceiveSequenceNumber", [n] =>
      some (member [(.sendSequenceNumber, .l n), (.receiveSequenceNumber, .l n)])
  | "eligible", [d, t] | "canStartBatch", [d, t] => some ⟨[], [.i d, .i t]⟩
  | "canAppendBatch", [n, t, x, y] => some ⟨[], [.i n, .i t, .i x, .i y]⟩
  | "beginKex", [d] | "releaseGate", [d] => some (member [(.keyExchanges, .i d)])
  | "selectable", [c, r] => some (member [(.caller, caller c), (.ready, .thunk (r == 1))])
  | "checkCaller", [c] => some (member [(.caller, caller c)])
  | "insertLocked", [d, x, p, y] => some (member (index d x y) [.entry (entry p)])
  | "bindLocked", [d, x, p, y] => some (member (index d x y) [.entry (entry p), .i 20])
  | "promoteLocked", [d, x, p, l, k, r] =>
      let f : Entry := ⟨3, if l == 1 then 10 else 11, some (if r == 1 then 20 else 21),
        if k == 1 then 0 else 1, 5⟩
      some (member (index d x p) [.entry (entry p), .entry f])
  | "ownsChannel", [same] =>
      some (member [] [.entry (entry 1), .obj (if same == 1 then 4 else 5)])
  | "removeLocked", [x, p, y] => some (member (index 0 x y) [.entry (entry p)])
  | "detachLocked", [n] =>
      let owners : List (Int × Nat) := if n <= 0 then [] else if n == 1 then [(10, 1)] else [(10, 1), (11, 2)]
      let peers : List (Int × Int) := if n <= 0 then [] else if n == 1 then [(20, 10)] else [(20, 10), (21, 11)]
      some (member [(.disconnected, bit (n < 0)), (.entriesByLocalRecipient, .localsMap owners),
                    (.localRecipientByRemoteRecipient, .peersMap peers)])
  | _, _ => none

def evaluate (ops : List Op) (name : String) (xs : List Int) : Option Outcome := do
  let i ← input name xs
  invoke ops i.fields i.args

end VM.Sample
