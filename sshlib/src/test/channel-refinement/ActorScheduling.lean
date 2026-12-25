/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  One opportunity to run the channel owner, packet writer or key callback.
  The external scheduler supplies readiness and callback timing. The selected
  JVM instructions decide whether the owner and writer actually proceed.
-/
import IndexEdits
import Keys

namespace SSH.Actors

inductive Input where
  | channel (event : Event) (ready : Bool := true)
  | key (request : VM.Keys.Input)

def packetType (e : Env) : Int :=
  match e.queue.head? with
  | some (.answer _ true) => 99
  | some (.answer _ false) => 100
  | _ => 98

def owner (d : Int) (active ready : Bool) (id : Nat) : Option Event := do
  let candidate ← VM.Writer.step d (.selectable (some active) ready)
  let next ← readBool candidate
  if !next then return .idle
  let check ← VM.Writer.step d (.checkpoint (some active))
  match check.exit with
  | .done => return .select id
  | .raises .cancelled => return .idle
  | _ => none

theorem owner_check (d : Int) (active ready : Bool) (id : Nat) :
    owner d active ready id = some (if active && ready then .select id else .idle) := by
  unfold owner
  rw [VM.Writer.selectable]
  cases active <;> cases ready <;> rfl

def choose (e : Env) (d : Int) (ready : Bool) : Event → Option Event
  | .select id => owner d (e.results id).isNone ready id
  | .writer => do
    let result ← VM.Writer.step d (.select (packetType e))
    let permitted ← readBool result
    return if permitted then .writer else .idle
  | ev => some ev

/-- Timed projection onto channel events. The reference uses no packet
    numbers, JVM jobs, or instruction results. Blocked ticks stay visible. -/
def project (e : Env) (d : Int) : Input → Event
  | .channel (.select id) ready =>
    if (e.results id).isNone && ready then .select id else .idle
  | .channel .writer _ => if d = 0 then .writer else .idle
  | .channel ev _ => ev
  | .key _ => .idle

theorem writer_check (e : Env) (d : Int) (valid : VM.Writer.valid d) (ready : Bool) :
    choose e d ready .writer = some (if d = 0 then .writer else .idle) := by
  rw [choose, VM.Writer.exactStep _ _ valid (by trivial)]
  have ordinary : ¬VM.Writer.control (packetType e) := by
    unfold VM.Writer.control packetType
    split <;> decide
  have blocked : ¬((1 ≤ packetType e ∧ packetType e ≤ 4) ∨ (7 ≤ packetType e ∧ packetType e ≤ 49)) :=
    ordinary
  by_cases h : d = 0
  · simp only [VM.Writer.spec, h, true_or, decide_true, ↓reduceIte]
    rfl
  · have no : ¬(d = 0 ∨ (1 ≤ packetType e ∧ packetType e ≤ 4) ∨
        (7 ≤ packetType e ∧ packetType e ≤ 49)) := fun z => z.elim h blocked
    simp only [VM.Writer.spec, decide_eq_false no, if_neg h]
    rfl

theorem chooses (e : Env) (d : Int) (valid : VM.Writer.valid d) (ev : Event) (ready : Bool) :
    choose e d ready ev = some (project e d (.channel ev ready)) := by
  cases ev <;> first | rfl | exact owner_check _ _ _ _ | exact writer_check e d valid ready

/-- The key scheduler may withhold a callback. This guard expresses its
    preconditions, including no 32-bit depth overflow. Nothing assumes
    eventual service, cooperative peers, or completion of delayed writes. -/
def enabled (k : VM.Keys.Epochs) : VM.Keys.Input → Bool
  | .beginKex => decide (k.holds < 2147483647)
  | .switch .send _ _ => decide (0 < k.holds)
  | .switch .receive _ _ => decide (k.inbound.generation < k.outbound.generation + k.holds.toNat)

theorem permitted (k : VM.Keys.Epochs) (req : VM.Keys.Input) :
    enabled k req = true ↔ VM.Keys.allowed k req := by
  cases req with
  | beginKex => exact decide_eq_true_iff
  | switch side _ _ => cases side <;> exact decide_eq_true_iff

def referenceKeys (k : VM.Keys.Epochs) : Input → VM.Keys.Epochs × List VM.Effect
  | .channel .. => (k, [])
  | .key req =>
    if enabled k req then
      let result := VM.Keys.spec k req
      (VM.Keys.advance k req result, result.effects)
    else (k, [])

def runKeys (k : VM.Keys.Epochs) : Input → Option (VM.Keys.Epochs × List VM.Effect)
  | .channel .. => some (k, [])
  | .key req => do
    if enabled k req then
      let result ← VM.Keys.step k req
      return (VM.Keys.advance k req result, result.effects)
    else return (k, [])

theorem key_step (k : VM.Keys.Epochs) (h : VM.Keys.valid k) (cmd : Input) :
    runKeys k cmd = some (referenceKeys k cmd) ∧ VM.Keys.valid (referenceKeys k cmd).1 := by
  cases cmd with
  | channel => exact ⟨rfl, h⟩
  | key req =>
    simp only [runKeys, referenceKeys]
    split
    · rename_i yes
      have ok := (permitted k req).mp yes
      rw [VM.Keys.exactStep k req h ok]
      exact ⟨rfl, VM.Keys.preserves k req h ok⟩
    · exact ⟨rfl, h⟩

end SSH.Actors
