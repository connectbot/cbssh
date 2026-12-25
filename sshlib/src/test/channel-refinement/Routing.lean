/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  The API remembers a peer-assigned number. The registry can already have a
  different session with that number when a command reaches the owner.
-/
import Bindings

namespace SSH

def Consistent (next : Nat) (peers : Bank Nat) (live : List Binding) : Prop :=
  ∀ b ∈ live, b.generation < next ∧ peers b.generation = b.peer ∧
    ∀ other ∈ live, other.peer = b.peer ∨ other.localId = b.localId → other = b

def Env.consistent (e : Env) := Consistent e.next e.peerNumber (e.live.map Link.binding)

theorem new_binding (e : Env) (ok : e.consistent) (n peer : Nat) (session : Bool)
    (fresh : available e n peer) :
    Consistent (e.next + 1) (put e.peerNumber e.next peer)
      (⟨e.next, n, peer, session⟩ :: e.live.map Link.binding) := by
  intro b hb
  rcases List.mem_cons.mp hb with rfl | mem
  · refine ⟨Nat.lt_succ_self _, by simp [put], ?_⟩
    intro other member eq
    rcases List.mem_cons.mp member with rfl | old
    · rfl
    · exact False.elim (eq.elim (fresh other old).1 (fresh other old).2)
  · obtain ⟨lt, owner, unique⟩ := ok b mem
    refine ⟨Nat.lt_succ_of_lt lt, by simp [put, (Nat.ne_of_lt lt), owner], ?_⟩
    intro other member eq
    rcases List.mem_cons.mp member with rfl | old
    · exact False.elim (eq.elim (Ne.symm (fresh b mem).1) (Ne.symm (fresh b mem).2))
    · exact unique other old eq

theorem Registration.preserves {e : Env} {ev : Event} {r : Registry}
    (step : Registration e ev r) (ok : e.consistent) : Consistent r.next r.peerNumber r.live := by
  cases step with
  | keep | call => exact ok
  | created n peer session fresh => exact new_binding e ok n peer session fresh
  | drop _ ls subset =>
      intro b hb
      obtain ⟨lt, bound, unique⟩ := ok b (subset _ hb)
      exact ⟨lt, bound, fun other mem => unique other (subset other mem)⟩

theorem initial_consistent : initial.env.consistent := by
  intro b mem
  exact False.elim (List.not_mem_nil mem)

theorem consistent_step (w : Abstract) (ev : Event) (ok : w.env.consistent) :
    (abstractStep w ev).1.env.consistent := (registry_boundary w ev).preserves ok

theorem registry_consistent (events : Nat → Event) (i : Nat) :
    (stateAt events i).env.consistent := by
  induction i with
  | zero => exact initial_consistent
  | succ i ih => exact consistent_step _ _ ih

def Env.byPeerNumber (e : Env) (ch : Nat) :=
  e.live.find? (fun l => l.peer == e.peerNumber ch)

theorem find_same (xs : List α) (p q : α → Bool) (agree : ∀ x ∈ xs, p x = q x) :
    xs.find? p = xs.find? q := by
  induction xs with
  | nil => rfl
  | cons x xs ih =>
      have head := agree x List.mem_cons_self
      have tail := ih (fun y hy => agree y (List.mem_cons_of_mem _ hy))
      simp [List.find?, head, tail]

/-- The two lookups coincide whenever the original generation is live. -/
theorem registered_session (e : Env) (ok : e.consistent) (ch : Nat) (l : Link)
    (found : e.byHandle ch = some l) : e.byPeerNumber ch = some l := by
  have gen : l.generation = ch := by simpa using List.find?_some found
  have owner := ok l.binding (List.mem_map.mpr ⟨l, List.mem_of_find?_eq_some found, rfl⟩)
  refine Eq.trans ?_ found
  apply find_same
  intro other mem
  have known : other.binding ∈ e.live.map Link.binding := List.mem_map.mpr ⟨other, mem, rfl⟩
  apply Bool.eq_iff_iff.mpr
  simp only [beq_iff_eq]
  subst ch
  constructor
  · intro peer
    exact congrArg Binding.generation (owner.2.2 _ known (.inl (peer.trans owner.2.1)))
  · intro same
    rw [← same]
    exact (ok _ known).2.1.symm

/-- Both wire directions resolve the same session. The same integer can
    still be a local ID of one session and the peer ID of a sibling. -/
theorem wire_addresses (e : Env) (ok : e.consistent) (l : Link) (mem : l ∈ e.live) :
    (e.byLocal l.localId).map Link.binding = some l.binding ∧
    (e.byPeerNumber l.generation).map Link.binding = some l.binding := by
  have owner := ok l.binding (List.mem_map.mpr ⟨l, mem, rfl⟩)
  have known : e.peerNumber l.generation = l.peer := owner.2.1
  constructor
  · cases found : e.byLocal l.localId with
    | none => exact False.elim ((List.find?_eq_none.mp found l mem) (by simp))
    | some link =>
        have same : link.localId = l.localId := by simpa using List.find?_some found
        exact congrArg some (owner.2.2 link.binding
          (List.mem_map.mpr ⟨link, List.mem_of_find?_eq_some found, rfl⟩) (.inr same))
  · cases found : e.byPeerNumber l.generation with
    | none => exact False.elim ((List.find?_eq_none.mp found l mem) (by simp [known]))
    | some link =>
        have same : link.peer = l.peer := by simpa [known] using List.find?_some found
        exact congrArg some (owner.2.2 link.binding
          (List.mem_map.mpr ⟨link, List.mem_of_find?_eq_some found, rfl⟩) (.inl same))

/-- Any candidate returned by number for a retired generation is stale. -/
theorem retired_session (e : Env) (ch : Nat) (l : Link)
    (gone : e.byHandle ch = none) (replacement : e.byPeerNumber ch = some l) :
    ch ≠ l.generation := by
  intro eq
  have missing := List.find?_eq_none.mp gone l (List.mem_of_find?_eq_some replacement)
  exact missing (by simp [eq])

end SSH
