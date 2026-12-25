/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import Scripts
import Refinement

namespace SSH
open Jvm

/-- Decode the actual return and completion calls. The decoder has no access
    to the abstract state, expected answer, pending token or input choice. -/
def observe (r : Result) : Option Decision :=
  match r.value, r.calls with
  | some (.bit true), [] => some .enqueue
  | some (.bit false), [] => some .refuse
  | none, [] => some .none
  | some (.promise _), [⟨_, .promise n, .boxed b, false⟩] => some (.resolve n b)
  | none, [⟨_, .promise n, .cause e, true⟩] => some (.fail n e)
  | some .nil, [] => some .unexpected
  | _, _ => none

/-- Null in answerChannelRequest means silence. In reply it means a protocol error. -/
def observeIncoming (r : Result) : Option Decision := do
  let answer ← match r.value with
    | some .nil => some none
    | some (.boxed b) => some (some b)
    | _ => none
  match r.calls with
  | [] => return .respond none answer
  | [⟨_, .sink, .report x, false⟩] => return .respond (some x) answer
  | _ => none

def decode (cmd : Command) (r : Result) : Option Decision :=
  match cmd with
  | .incoming .. => observeIncoming r
  | _ => observe r

theorem decode_expected (s : Spec) (cmd : Command) :
    decode cmd (expected (s.step cmd)) = some (s.step cmd).2 := by
  cases cmd with
  | incoming w sess r => cases w <;> cases sess <;> cases r <;> rfl
  | offer k id =>
      rcases s with ⟨_ | _ | _, _ | _⟩ <;> cases id <;> cases k <;> rfl
  | write => rcases s with ⟨_ | _ | _, _⟩ <;> rfl
  | reply b => rcases s with ⟨_ | _ | _, _⟩ <;> rfl
  | abort c _ => rcases s with ⟨_ | _ | _, _⟩ <;> rfl

theorem resulting_fields (outcome : Spec × Decision) :
    (expected outcome).fields = outcome.1.image := by
  rcases outcome with ⟨s, d⟩
  cases d <;> rfl

def implementationRun (bank : Bank Fields) : Script α → Option (Bank Fields × α)
  | .done x => some (bank, x)
  | .create ch rest => do
      let r ← invoke compiled.init {} [.self]
      implementationRun (put bank ch r.fields) rest
  | .call ch cmd next => do
      let r ← execute compiled (bank ch) cmd
      let d ← decode cmd r
      implementationRun (put bank ch r.fields) (next d)

def imageBank (bank : Bank Spec) : Bank Fields := fun ch => (bank ch).image

theorem image_put (b : Bank Spec) (ch : Nat) (v : Spec) :
    put (imageBank b) ch v.image = imageBank (put b ch v) := by
  funext key
  simp only [imageBank, put]
  split <;> rfl

/-- Contextual refinement, including any number of other sessions and calls
    on a channel between completing its promise and resuming its caller. -/
theorem composition (script : Script α) (b : Bank Spec) :
    implementationRun (imageBank b) script =
      some (imageBank (referenceRun b script).1, (referenceRun b script).2) := by
  induction script generalizing b with
  | done x => rfl
  | create ch rest ih =>
      simp only [implementationRun, constructor, bind, Option.bind, referenceRun]
      rw [image_put, ih]
  | call ch cmd next ih =>
      rw [implementationRun, show imageBank b ch = (b ch).image from rfl,
          simulation, referenceRun]
      simp only [bind, Option.bind, decode_expected, resulting_fields]
      rw [image_put, ih]

end SSH
