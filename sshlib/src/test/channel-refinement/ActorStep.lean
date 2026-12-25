/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Simulation of one scheduled operation. The implementation uses registry
  edits, both map lookups, owner eligibility and cancellation, packet writer
  admission, the channel request kernel, and directional key installation.
-/
import ActorRegistration
import ActorScheduling

namespace SSH.Actors

def actorScript (s : VM.Registry.Index) (e : Env) : Event → Option (Script Tick)
  | .dispatch id err => routedDispatch e id err (resolve s e)
  | ev => some (schedule e ev)

theorem script_matches (e : Env) (ok : e.consistent) (ev : Event) :
    actorScript (index e) e ev = some (schedule e ev) := by
  cases ev <;> try rfl
  rw [actorScript, show resolve (index e) e = e.byPeerNumber from funext (resolves e ok)]
  exact dispatch_refines e ok _ _

structure Model where
  world : Abstract
  keys : VM.Keys.Epochs

structure Machine where
  world : Concrete
  table : VM.Registry.Index
  keys : VM.Keys.Epochs

def encode (m : Model) : Machine := ⟨image m.world, index m.world.env, m.keys⟩
def well (m : Model) := m.world.env.consistent ∧ VM.Keys.valid m.keys

def normalized (m : Model) (cmd : Input) : Event := project m.world.env m.keys.holds cmd

def actorChoice (s : Machine) : Input → Option Event
  | .channel ev ready => choose s.world.env s.keys.holds ready ev
  | .key _ => some .idle

theorem choice_matches (m : Model) (ok : well m) (cmd : Input) :
    actorChoice (encode m) cmd = some (normalized m cmd) := by
  cases cmd with
  | channel ev ready => exact chooses _ _ ⟨ok.2.1, ok.2.2.1⟩ ev ready
  | key => rfl

abbrev Output := List Observation × List VM.Effect

def reference (m : Model) (cmd : Input) : Model × Output :=
  let (w, out) := abstractStep m.world (normalized m cmd)
  let (next, log) := referenceKeys m.keys cmd
  (⟨w, next⟩, out, log)

def run (s : Machine) (cmd : Input) : Option (Machine × Output) := do
  let ev ← actorChoice s cmd
  let (table, actual) ← publication s.table s.world.env ev
  let script ← actorScript s.table s.world.env actual
  let (bank, env, out) ← implementationRun s.world.bank script
  let (next, log) ← runKeys s.keys cmd
  return (⟨⟨bank, env⟩, table, next⟩, out, log)

theorem progress (m : Model) (ok : well m) (cmd : Input) : well (reference m cmd).1 :=
  ⟨consistent_step m.world (normalized m cmd) ok.1, (key_step _ ok.2 cmd).2⟩

theorem step_exact (m : Model) (ok : well m) (cmd : Input) :
    run (encode m) cmd = some (encode (reference m cmd).1, (reference m cmd).2) := by
  obtain ⟨actual, table, same⟩ := publication_refines m.world.env ok.1 (normalized m cmd)
  rw [run, choice_matches m ok]
  simp only [encode, image, bind, Option.bind, table, script_matches _ ok.1 actual, same,
    composition, (key_step _ ok.2 cmd).1, reference, index_follows]
  rfl

end SSH.Actors
