/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import RegistryMethods
import RegistrySafety

namespace VM.Registry

theorem open_iff (s : Index) : openTest s = true ↔ s.closed = false := by
  unfold openTest
  cases s.closed <;> decide

theorem absent_iff {α : Type} (x : Option α) : absent x = true ↔ x = none := by
  cases x <;> simp [absent]

theorem insertExact (s : Index) (e : Entry) : step s (.insert e) = some (insert s e) := by
  rw [insertLocked]
  simp only [insert, open_iff, absent_iff]
  by_cases a : s.closed = false
  · by_cases b : s.owners.lookup e.number = none
    · cases e.peer with
      | none => simp [a, b]
      | some r => by_cases c : s.peers.lookup r = none <;> simp [a, b, c]
    · simp [a, b]
  · simp [a]

theorem bindExact (s : Index) (e : Entry) (r : Int) : step s (.bind e r) = some (bind s e r) := by
  rw [bindLocked]
  simp only [bind, open_iff, absent_iff]
  by_cases a : s.closed = false
  · by_cases b : s.owners.lookup e.number = some e.id
    · by_cases c : e.peer = none
      · by_cases d : s.peers.lookup r = none <;> simp [a, b, c, d]
      · simp [a, b, c]
    · simp [a, b]
  · simp [a]

theorem promoteExact (s : Index) (e f : Entry) (ok : f.peer ≠ none) :
    step s (.promote e f) = some (promote s e f) := by
  rcases f with ⟨id, l, peer, kind, chan⟩
  cases peer with
  | none => contradiction
  | some r =>
    rw [promoteLocked]
    simp [promote, open_iff, test, localPut]
    by_cases a : s.closed = false
    · by_cases b : s.owners.lookup e.number = some e.id
      · by_cases c : l = e.number
        · by_cases d : kind = e.kind
          · cases e.peer with
            | none => simp [a, b, c, d]
            | some x => by_cases eq : r = x <;> simp [a, b, c, d, eq]
          · simp [a, b, c, d]
        · simp [a, b, c]
      · simp [a, b]
    · simp [a]

theorem removeExact (s : Index) (e : Entry) : step s (.remove e) = some (remove s e) := by
  rw [removeLocked]
  by_cases owner : s.owners.lookup e.number = some e.id
  · cases peer : e.peer with
    | none => simp [remove, owner, peer]
    | some r =>
      cases lookup : s.peers.lookup r with
      | none => simp [remove, owner, peer, lookup]
      | some l => by_cases eq : l = e.number <;> simp [remove, owner, peer, lookup, test, eq]
  · simp [remove, owner]

theorem exactStep (s : Index) (i : Input) (_ : valid s) (ok : allowed s i) :
    step s i = some (spec s i) := by
  cases i with
  | insert e => exact insertExact s e
  | bind e r => exact bindExact s e r
  | promote e f => exact promoteExact s e f ok
  | owns e c =>
    rw [ownsChannel]
    by_cases eq : e.channel = c <;> simp [spec, eq, deny]
  | remove e => exact removeExact s e
  | detach => exact detachLocked s
  | order => rfl

theorem histories {xs last} :
    History step advance allowed empty xs last ↔
    History (fun a i => some (spec a i)) advance allowed empty xs last :=
  sameHistories exactStep preserves (by simp [valid, empty])

theorem stalePromotion (s : Index) (p e : Entry) (established : e.peer ≠ none)
    (stale : ¬live s p) : step s (.promote p e) = some deny := by
  unfold live at stale
  rw [promoteExact s p e established]
  simp [promote, stale]

end VM.Registry
