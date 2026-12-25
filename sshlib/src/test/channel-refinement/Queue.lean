/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import Ownership

namespace SSH.Coherent
variable {a : Ledger} {past : Observation → Prop}

theorem requeue (h : Coherent a past) (rest : List Packet)
    (same : ∀ ch, waiting ch rest = waiting ch a.queue) :
    Coherent { a with queue := rest } past := by
  refine ⟨?_, h.bound, h.unique, ?_, h.issued⟩
  · intro ch ge
    exact (same ch).trans (h.fresh ch ge)
  · intro running l mem
    exact (same l.generation).trans (h.queued running l mem)

theorem answered (h : Coherent a past) (peer : Nat) (b : Bool) :
    Coherent (a.push (.answer peer b)) past := by
  unfold Ledger.push
  split
  · exact h
  · apply h.requeue
    simp [waiting]

theorem dispatched (h : Coherent a past) (l : Link) (id : Nat) (r : Request)
    (mem : l ∈ a.live) (free : r.want = true → (a.bank l.generation).queue = .free) :
    Coherent (a.dispatch l id r) past := by
  unfold Ledger.dispatch
  cases want : r.want with
  | false =>
      simp only [Bool.false_eq_true, ↓reduceIte, Ledger.push]
      split
      · exact h
      · apply h.requeue
        simp [waiting, want]
  | true =>
      simp only [↓reduceIte]
      have empty := free want
      cases fail : a.failure <;> simp [Ledger.push, fail, Ledger.store] <;>
        refine ⟨?_, h.bound, h.unique, ?_, ?_⟩
      · intro ch ge
        have ne := Nat.ne_of_gt (Nat.lt_of_lt_of_le (h.bound l mem) ge)
        simpa [waiting, ne] using h.fresh ch ge
      · intro _ x live
        have before := h.queued fail x live
        by_cases eq : x.generation = l.generation
        · obtain rfl := h.unique x live l mem eq
          simp [empty, reservation, waiting] at before
          simpa [put, waiting, want, reservation] using before
        · simpa [put, waiting, eq] using before
      · intro x live t
        by_cases eq : x.generation = l.generation
        · simp [put, eq]
        · simpa [put, eq] using h.issued x live t
      · exact h.fresh
      · exact fun running => nomatch running
      · intro x live t
        by_cases eq : x.generation = l.generation
        · simp [put, eq]
        · simpa [put, eq] using h.issued x live t

theorem selected_request (h : Coherent a past) (ch peer id : Nat) (r : Request)
    (rest : List Packet) (want : r.want = true) (enabled : a.failure = none)
    (head : a.queue = .request ch peer id r :: rest)
    (wrote : past (.writing (.request ch peer id r))) :
    Coherent (a.write (.request ch peer id r) rest) past := by
  have owns (x : Link) (live : x ∈ a.live) (same : x.generation = ch) :
      x.peer = peer ∧ (a.bank ch).queue = .reserved ⟨id, kindOf r.name⟩ ∧
      waiting ch rest = [] := by
    have seen := h.queued enabled x live
    rw [same, head] at seen
    cases slot : (a.bank ch).queue <;>
      simp [waiting, want, slot, reservation] at seen
    exact ⟨seen.1.1.symm, congrArg Obligation.reserved seen.1.2.symm,
      by simpa [waiting] using seen.2⟩
  simp only [Ledger.write, want, ↓reduceIte, Ledger.store]
  refine ⟨?_, h.bound, h.unique, ?_, ?_⟩
  · intro c later
    have noFuture := h.fresh c later
    rw [head] at noFuture
    by_cases eq : c = ch
    · simp [waiting, want, eq] at noFuture
    · simpa [waiting, eq] using noFuture
  · intro _ x live
    by_cases eq : x.generation = ch
    · obtain ⟨_, slot, empty⟩ := owns x live eq
      simp [put, eq, Spec.step, slot, empty, reservation]
    · simpa [head, waiting, put, eq] using h.queued enabled x live
  · intro x live t
    by_cases eq : x.generation = ch
    · obtain ⟨recipient, slot, _⟩ := owns x live eq
      intro owed
      simp [put, eq, Spec.step, slot] at owed
      subst t
      exact ⟨r, want, rfl, by simpa [eq, recipient] using wrote⟩
    · simpa [put, eq] using h.issued x live t

theorem written (h : Coherent a past) (p : Packet) (rest : List Packet)
    (enabled : a.failure = none) (head : a.queue = p :: rest) (wrote : past (.writing p)) :
    Coherent (a.write p rest) past := by
  cases p with
  | answer =>
      apply h.requeue
      simp [waiting, head]
  | request ch peer id r =>
      cases want : r.want with
      | true => exact h.selected_request ch peer id r rest want enabled head wrote
      | false =>
          simp only [Ledger.write, want, Bool.false_eq_true, ↓reduceIte]
          apply h.requeue
          simp [waiting, want, head]

theorem preserved (h : Coherent a past) (b : Ledger) (seen : List Observation)
    (step : Change a seen b) (now : ∀ o ∈ seen, past o) :
    Coherent b past := by
  cases step with
  | idle => exact h
  | «open» n peer session => exact h.opened n peer session
  | localClose ch => exact h.closing ch
  | remoteClose l c mem => exact h.closed l mem _
  | dispatch l id r live free => exact h.dispatched l id r live free
  | answer peer b => exact h.answered peer b
  | writing p rest enabled head observed => exact h.written p rest enabled head (now _ observed)
  | fail => exact ⟨fun _ _ => rfl, h.bound, h.unique, (fun bad => nomatch bad), h.issued⟩
  | reply ch b => exact h.replied ch b

end SSH.Coherent
