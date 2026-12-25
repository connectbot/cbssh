/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  A context can branch on the response of every method, keep arbitrarily
  many objects and switch between them. It cannot inspect private fields.
-/
import ChannelSpec

namespace SSH

abbrev Bank (α : Type) := Nat → α

def put (m : Bank α) (i : Nat) (v : α) : Bank α :=
  fun j => if j = i then v else m j

inductive Script (α : Type) where
  | done (result : α)
  | create (channel : Nat) (rest : Script α)
  | call (channel : Nat) (cmd : Command) (next : Decision → Script α)

def Script.bind (p : Script α) (k : α → Script β) : Script β :=
  match p with
  | .done x => k x
  | .create ch rest => .create ch (rest.bind k)
  | .call ch cmd next => .call ch cmd (fun d => (next d).bind k)

instance : Monad Script where
  pure := .done
  bind := Script.bind

def referenceRun (bank : Bank Spec) : Script α → Bank Spec × α
  | .done x => (bank, x)
  | .create ch rest => referenceRun (put bank ch {}) rest
  | .call ch cmd next =>
      let (s, d) := (bank ch).step cmd
      referenceRun (put bank ch s) (next d)

end SSH
