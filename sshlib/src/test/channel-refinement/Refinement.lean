/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  The refinement map forgets the accepted program's identity and the exact
  name of a pending program. The compiled methods must still pick the right
  promise, return value and completion effects, including their order.
-/
import Compiled

namespace SSH

open Jvm

def Spec.image (s : Spec) : Fields :=
  match s.queue with
  | .free => { started := s.winner.isSome }
  | .reserved t => ⟨some t.id, false, t.kind.program, s.winner.isSome⟩
  | .owed t => ⟨some t.id, true, t.kind.program, s.winner.isSome⟩

def expected (outcome : Spec × Decision) : Result :=
  let f := outcome.1.image
  match outcome.2 with
  | .enqueue => ⟨f, some (.bit true), []⟩
  | .refuse => ⟨f, some (.bit false), []⟩
  | .none => ⟨f, none, []⟩
  | .resolve id b =>
      ⟨f, some (.promise id), [⟨f, .promise id, .boxed b, false⟩]⟩
  | .fail id cause =>
      ⟨f, none, [⟨f, .promise id, .cause cause, true⟩]⟩
  | .unexpected => ⟨f, some .nil, []⟩
  | .respond info reply =>
      let calls := match info with
        | none => []
        | some x => [⟨f, .sink, .report x, false⟩]
      ⟨f, some (match reply with | none => .nil | some b => .boxed b), calls⟩

theorem constructor :
    invoke compiled.init {} [.self] = some ⟨Spec.image {}, none, []⟩ := by rfl

set_option maxRecDepth 8192
set_option maxHeartbeats 4000000

theorem session_guard (same active ready : Bool) :
    currentSession compiled same active ready =
      some ⟨{}, some (.bit (same && ready)), []⟩ := by
  cases same <;> cases ready <;> rfl

/-- The guarded abort can be a no-op even when the query is wrong. -/
theorem pending_exact (f : Fields) :
    invoke compiled.inspect f [.self] =
      some ⟨f, some (.bit f.pending.isSome), []⟩ := by
  rcases f with ⟨_ | _, _, _, _⟩ <;> rfl

theorem issued_owner (s : Spec) :
    invoke compiled.issuedOwner s.image [.self] =
      some ⟨s.image, some (reference .promise s.issuedOwner), []⟩ := by
  rcases s with ⟨_ | ⟨_, _⟩ | ⟨_, _⟩, _⟩ <;> rfl

theorem admission (s : Spec) (kind : Kind) (id : Option Nat) :
    execute compiled s.image (.offer kind id) = some (expected (s.step (.offer kind id))) := by
  rcases s with ⟨_ | ⟨_, _⟩ | ⟨_, _⟩, _ | _⟩ <;> cases kind <;> cases id <;> rfl

theorem issuance (s : Spec) :
    execute compiled s.image .write = some (expected (s.step .write)) := by
  rcases s with ⟨_ | ⟨_, _⟩ | ⟨_, _⟩, _⟩ <;> rfl

theorem response (s : Spec) (b : Bool) :
    execute compiled s.image (.reply b) = some (expected (s.step (.reply b))) := by
  rcases s with ⟨_ | ⟨_, _⟩ | ⟨_, k⟩, _⟩
  · rfl
  · rfl
  · cases k <;> cases b <;> rfl

theorem teardown (s : Spec) (cause : Nat) :
    execute compiled s.image (.abort cause) = some (expected (s.step (.abort cause))) := by
  rcases s with ⟨_ | ⟨_, _⟩ | ⟨_, _⟩, _⟩ <;> rfl

theorem guarded_teardown (s : Spec) (cause : Nat) :
    execute compiled s.image (.abort cause true) = some (expected (s.step (.abort cause true))) := by
  rcases s with ⟨_ | ⟨_, _⟩ | ⟨_, _⟩, _⟩ <;> rfl

theorem incoming (s : Spec) (w session : Bool) (report : Option Nat) :
    execute compiled s.image (.incoming w session report) =
      some (expected (s.step (.incoming w session report))) := by
  cases w <;> cases session <;> cases report <;> rfl

theorem simulation (s : Spec) (cmd : Command) :
    execute compiled s.image cmd = some (expected (s.step cmd)) := by
  cases cmd with
  | offer k id => exact admission s k id
  | write => exact issuance s
  | reply b => exact response s b
  | abort c peer => cases peer with
      | false => exact teardown s c
      | true => exact guarded_teardown s c
  | incoming w sess r => exact incoming s w sess r

end SSH
