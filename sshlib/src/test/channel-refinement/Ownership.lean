/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  The outstanding ticket in each live session agrees with the projection
  of the shared writer queue onto that session. An owed ticket has an
  actual earlier write with the same caller, peer and request kind.
-/
import Projection

namespace SSH

def waiting (ch : Nat) (packets : List Packet) : List (Nat × Ticket) :=
  packets.filterMap fun p => match p with
    | .request c peer id r =>
        if ch = c ∧ r.want then some (peer, ⟨id, kindOf r.name⟩) else none
    | _ => none

def reservation (peer : Nat) : Obligation → List (Nat × Ticket)
  | .reserved t => [(peer, t)]
  | _ => []

def issuedTo (past : Observation → Prop) (l : Link) (t : Ticket) : Prop :=
  ∃ r : Request, r.want = true ∧ kindOf r.name = t.kind ∧
    past (.writing (.request l.generation l.peer t.id r))

structure Coherent (a : Ledger) (past : Observation → Prop) : Prop where
  fresh : ∀ ch, a.next ≤ ch → waiting ch a.queue = []
  bound : ∀ l ∈ a.live, l.generation < a.next
  unique : ∀ l ∈ a.live, ∀ r ∈ a.live, l.generation = r.generation → l = r
  queued : a.failure = none → ∀ l ∈ a.live,
    waiting l.generation a.queue = reservation l.peer (a.bank l.generation).queue
  issued : ∀ l ∈ a.live, ∀ t, (a.bank l.generation).queue = .owed t → issuedTo past l t

namespace Coherent
variable {a : Ledger} {past : Observation → Prop}

theorem later (h : Coherent a past) (future : Observation → Prop)
    (keep : ∀ o, past o → future o) : Coherent a future := by
  refine ⟨h.fresh, h.bound, h.unique, h.queued, ?_⟩
  intro l live t owed
  obtain ⟨r, want, kind, wrote⟩ := h.issued l live t owed
  exact ⟨r, want, kind, keep _ wrote⟩

theorem opened (h : Coherent a past) (n peer : Nat) (session : Bool) :
    Coherent { a with
      next := a.next + 1
      bank := put a.bank a.next {}
      live := { generation := a.next, localId := n, peer, session } :: a.live } past := by
  constructor
  · exact fun ch later => h.fresh ch (Nat.le_of_succ_le later)
  · intro l live
    rcases List.mem_cons.mp live with rfl | old
    · exact Nat.lt_succ_self _
    · exact Nat.lt_succ_of_lt (h.bound l old)
  · intro l live r other same
    rcases List.mem_cons.mp live with rfl | left <;>
      rcases List.mem_cons.mp other with rfl | right
    · rfl
    · exact False.elim ((Nat.ne_of_lt (h.bound r right)) same.symm)
    · exact False.elim ((Nat.ne_of_lt (h.bound l left)) same)
    · exact h.unique _ left _ right same
  · intro running l live
    rcases List.mem_cons.mp live with rfl | old
    · simp [put, h.fresh a.next (Nat.le_refl _), reservation]
    · simpa [put, Nat.ne_of_lt (h.bound l old)] using h.queued running l old
  · intro l live t owed
    rcases List.mem_cons.mp live with rfl | old
    · simp [put] at owed
    · simp [put, Nat.ne_of_lt (h.bound l old)] at owed
      exact h.issued l old t owed

theorem closing (h : Coherent a past) (ch : Nat) :
    Coherent { a with live := a.live.map fun l =>
      if l.generation == ch then { l with sentClose := true } else l } past := by
  refine ⟨h.fresh, ?_, ?_, ?_, ?_⟩
  · intro l mem
    obtain ⟨x, old, rfl⟩ := List.mem_map.mp mem
    split <;> exact h.bound x old
  · intro l mem r other eq
    obtain ⟨x, left, rfl⟩ := List.mem_map.mp mem
    obtain ⟨y, right, rfl⟩ := List.mem_map.mp other
    have same : x.generation = y.generation := by split at eq <;> split at eq <;> exact eq
    rw [h.unique _ left _ right same]
  · intro running l mem
    obtain ⟨x, old, rfl⟩ := List.mem_map.mp mem
    split <;> exact h.queued running x old
  · intro l mem t
    obtain ⟨x, old, rfl⟩ := List.mem_map.mp mem
    split <;> exact h.issued x old t

theorem closed (h : Coherent a past) (l : Link) (mem : l ∈ a.live) (s : Spec) :
    Coherent { a with
      live := a.live.filter (·.localId != l.localId)
      bank := put a.bank l.generation s } past := by
  have left (r : Link) (live : r ∈ a.live.filter (·.localId != l.localId)) :
      r ∈ a.live ∧ r.generation ≠ l.generation := by
    obtain ⟨old, different⟩ := List.mem_filter.mp live
    refine ⟨old, fun eq => ?_⟩
    rw [h.unique r old l mem eq] at different
    simp at different
  refine ⟨h.fresh, fun x hx => h.bound _ (left x hx).1,
    fun x hx y hy => h.unique _ (left x hx).1 _ (left y hy).1, ?_, ?_⟩
  · intro running r live
    simpa [put, (left r live).2] using h.queued running r (left r live).1
  · intro r live t
    simpa [put, (left r live).2] using h.issued r (left r live).1 t

theorem replied (h : Coherent a past) (ch : Nat) (b : Bool) :
    Coherent (a.store ch ((a.bank ch).step (.reply b)).1) past := by
  refine ⟨h.fresh, h.bound, h.unique, ?_, ?_⟩
  · intro running l mem
    rw [show (a.store ch _).queue = a.queue from rfl, h.queued running l mem]
    by_cases eq : l.generation = ch
    · subst ch
      cases s : (a.bank l.generation).queue <;> simp [Ledger.store, put, Spec.step, s, reservation]
    · simp [Ledger.store, put, eq]
  · intro l mem t
    by_cases eq : l.generation = ch
    · subst ch
      cases s : (a.bank l.generation).queue <;>
        simp [Ledger.store, put, Spec.step, s] <;> exact h.issued l mem _ s
    · simpa [Ledger.store, put, eq] using h.issued l mem t

end Coherent
end SSH
