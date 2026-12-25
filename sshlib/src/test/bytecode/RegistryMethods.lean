/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import Compiled
import RegistrySpec

namespace VM.Registry
set_option maxRecDepth 8192
set_option maxHeartbeats 1500000

def heap (s : Index) : Heap := [(.disconnected, bit s.closed),
  (.entriesByLocalRecipient, .localsMap s.owners), (.localRecipientByRemoteRecipient, .peersMap s.peers)]

def step (s : Index) : Input → Option Outcome
  | .insert e => invoke Compiled.insertLocked (heap s) [.self, .entry e]
  | .bind e r => invoke Compiled.bindLocked (heap s) [.self, .entry e, .i r]
  | .promote e f => invoke Compiled.promoteLocked (heap s) [.self, .entry e, .entry f]
  | .owns e c => invoke Compiled.ownsChannel (heap s) [.self, .entry e, .obj c]
  | .remove e => invoke Compiled.removeLocked (heap s) [.self, .entry e]
  | .detach => invoke Compiled.detachLocked (heap s) [.self]
  | .order _ => some finished

def openTest (s : Index) := test .eq (if s.closed then 1 else 0) 0
def absent {α : Type} (x : Option α) := x.isSome != true

theorem insertLocked (s : Index) (e : Entry) : step s (.insert e) =
    if openTest s then
      if absent (s.owners.lookup e.number) then
        match e.peer with
        | none => some (boolResult true [localPut e])
        | some r =>
          if absent (s.peers.lookup r) then some (boolResult true [localPut e, peerPut e.number r])
          else some deny
      else some deny
    else some deny := by
  rcases e with ⟨_, _, peer, _, _⟩
  cases peer <;> rfl

theorem bindLocked (s : Index) (e : Entry) (r : Int) : step s (.bind e r) =
    if openTest s then
      if (decide (s.owners.lookup e.number = some e.id)) == false then some deny
      else if absent e.peer then
        if absent (s.peers.lookup r) then
          some (boolResult true [.call .setPeer [.obj e.id, .i r], peerPut e.number r])
        else some deny
      else some deny
    else some deny := by rfl

theorem promoteLocked (s : Index) (e : Entry) (id kind chan : Nat) (l r : Int) :
    step s (.promote e ⟨id, l, some r, kind, chan⟩) =
    if openTest s then
      if (decide (s.owners.lookup e.number = some e.id)) == true then
        if test .ne l e.number then some deny
        else if (decide (kind = e.kind)) == true then
          match e.peer with
          | none => some deny
          | some bound =>
            if test .eq r bound then some (boolResult true [.call .putLocal [.i e.number, .obj id]])
            else some deny
        else some deny
      else some deny
    else some deny := by
  rcases e with ⟨_, _, peer, _, _⟩
  cases peer <;> rfl

theorem ownsChannel (s : Index) (e : Entry) (c : Nat) : step s (.owns e c) =
    if decide (e.channel = c) == false then some deny else some (boolResult true) := by rfl

theorem removeLocked (s : Index) (e : Entry) : step s (.remove e) =
    let first := Effect.call .removeLocal [.i e.number]
    if (decide (s.owners.lookup e.number = some e.id)) == true then
      match e.peer with
      | none => some (finished [first])
      | some r =>
        let log := [first, Effect.call .removePeer [.i r]]
        if (s.peers.lookup r).isSome != false then (do
          let x ← s.peers.lookup r
          if test .eq x e.number then some (finished log)
          else some ⟨.raises .state, log⟩)
        else some ⟨.raises .state, log⟩
    else some ⟨.raises .state, [first]⟩ := by
  rcases e with ⟨_, _, peer, _, _⟩
  cases peer <;> rfl

theorem detachLocked (s : Index) : step s .detach = some (detach s) := by rfl

end VM.Registry
