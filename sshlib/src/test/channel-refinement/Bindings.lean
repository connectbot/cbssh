/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Recover the creation of every live channel from open events. A local
  handle identifies one generation, including after both numbers are reused.
-/
import Observable
import Histories

namespace SSH

def Link.binding (l : Link) : Binding := ⟨l.generation, l.localId, l.peer, l.session⟩

def invocations (out : List Observation) : List Nat :=
  out.filterMap fun o => match o with
    | .invoked _ ch _ => some ch
    | _ => none

structure Registry where
  next : Nat
  live : List Binding
  calls : List Nat
  peerNumber : Bank Nat

def registry (t : Tick) : Registry :=
  ⟨t.1.next, t.1.live.map Link.binding, invocations t.2, t.1.peerNumber⟩

def available (e : Env) (n peer : Nat) : Prop :=
  ∀ b ∈ e.live.map Link.binding, b.peer ≠ peer ∧ b.localId ≠ n

inductive Registration (e : Env) : Event → Registry → Prop
  | keep (ev) : Registration e ev ⟨e.next, e.live.map Link.binding, [], e.peerNumber⟩
  | drop (ev) (ls : List Binding) (fewer : ∀ b ∈ ls, b ∈ e.live.map Link.binding) :
      Registration e ev ⟨e.next, ls, [], e.peerNumber⟩
  | created (n peer session) (fresh : available e n peer) :
      Registration e (.open n peer session)
        ⟨e.next + 1, ⟨e.next, n, peer, session⟩ :: e.live.map Link.binding, [], put e.peerNumber e.next peer⟩
  | call (id ch req valid) (known : ch < e.next) : Registration e (.invoke id ch req valid)
      ⟨e.next, e.live.map Link.binding, [ch], e.peerNumber⟩

theorem free_numbers (e : Env) (n peer : Nat)
    (ok : ¬(e.disconnected.isSome || e.live.any (fun l => l.localId == n || l.peer == peer)) = true) :
    available e n peer := by
  intro b mem
  obtain ⟨l, present, rfl⟩ := List.mem_map.mp mem
  change l.peer ≠ peer ∧ l.localId ≠ n
  constructor <;> intro same <;>
    exact ok (Bool.or_eq_true_iff.mpr (.inr (List.any_eq_true.mpr ⟨l, present, by simp [same]⟩)))

theorem previous_binding (ls : List Link) (f : Link → Bool) :
    ∀ b ∈ (ls.filter f).map Link.binding, b ∈ ls.map Link.binding := by
  intro b member
  obtain ⟨l, mem, eq⟩ := List.mem_map.mp member
  exact List.mem_map.mpr ⟨l, (List.mem_filter.mp mem).1, eq⟩

theorem closed_bindings (ls : List Link) (ch : Nat) :
    (ls.map fun l => if l.generation == ch then { l with sentClose := true } else l).map
      Link.binding = ls.map Link.binding := by
  rw [List.map_map, List.map_inj_left]
  intro l _
  simp only [Function.comp_apply]
  split <;> rfl

theorem resume_registry (e : Env) (i : Nat) : registry (e.resume i) = registry (e, []) := by
  simp only [Env.resume, Env.finish]
  repeat' first | rfl | split

set_option maxHeartbeats 1200000

theorem registry_boundary (w : Abstract) (ev : Event) :
    Registration w.env ev (registry ((abstractStep w ev).1.env, (abstractStep w ev).2)) := by
  change Registration w.env ev (registry (referenceRun w.bank (schedule w.env ev)).2)
  cases ev <;>
    simp only [schedule, Env.dispatch, Env.offer, Env.writer, Env.receipt, resume_registry,
      Env.finish, Env.updateCall, Env.failWrites, Env.incoming, Env.report,
      Env.enqueue, Env.violation, Env.close, Env.reply, Env.settle, abort,
      retire, pure, bind, Script.bind, Id.run, referenceRun] <;>
    repeat' first
      | exact Registration.keep _
      | exact Registration.created _ _ _ (free_numbers _ _ _ (by assumption))
      | exact Registration.drop _ [] (fun _ h => nomatch h)
      | exact Registration.drop _ _ (previous_binding _ _)
      | simp only [referenceRun]
      | split
  all_goals
    first
      | exact Registration.call _ _ _ _ (by simp_all)
      | simp only [registry, closed_bindings]
        exact Registration.keep _

def assignment (ev : Event) (n next : Nat) : Option Binding :=
  match ev with
  | .open localId peer session =>
      if n < next then some ⟨n, localId, peer, session⟩ else none
  | _ => none

def openings (events : Nat → Event) (i : Nat) : Option Binding :=
  assignment (events i) (stateAt events i).env.next (stateAt events (i + 1)).env.next

theorem opening_source (events : Nat → Event) (i : Nat) (b : Binding)
    (created : openings events i = some b) :
    events i = .open b.localId b.peer b.session ∧
      (stateAt events i).env.next = b.generation ∧
      b.generation < (stateAt events (i + 1)).env.next := by
  unfold openings assignment at created
  split at created
  · split at created
    · cases created
      exact ⟨by assumption, rfl, by assumption⟩
    · contradiction
  · contradiction

theorem Registration.mono {e : Env} {ev : Event} {r : Registry}
    (step : Registration e ev r) : e.next ≤ r.next := by cases step <;> simp

theorem generations_increase (events : Nat → Event) (i j : Nat) (le : i ≤ j) :
    (stateAt events i).env.next ≤ (stateAt events j).env.next := by
  induction le with
  | refl => exact Nat.le_refl _
  | @step k _ ih =>
      exact Nat.le_trans ih (registry_boundary (stateAt events k) (events k)).mono

theorem allocation_order (events : Nat → Event) : allocated events (openings events) := by
  refine ⟨fun i b h => (opening_source events i b h).1, ?_⟩
  intro i j a b earlier first second
  rw [← (opening_source events j b second).2.1]
  exact Nat.lt_of_lt_of_le (opening_source events i a first).2.2
    (generations_increase events (i + 1) j earlier)

theorem Registration.introduced {e : Env} {ev : Event} {r : Registry}
    (step : Registration e ev r) (b : Binding) (found : b ∈ r.live) :
    b ∈ e.live.map Link.binding ∨ assignment ev e.next r.next = some b := by
  cases step with
  | keep | call => exact .inl found
  | drop _ _ fewer => exact .inl (fewer b found)
  | created =>
      rcases List.mem_cons.mp found with rfl | earlier
      · exact .inr (by simp [assignment])
      · exact .inl earlier

theorem created_before (events : Nat → Event) (b : Binding) (i : Nat)
    (present : b ∈ (stateAt events i).env.live.map Link.binding) :
    ∃ start, start < i ∧ openings events start = some b := by
  induction i with
  | zero => exact False.elim (List.not_mem_nil present)
  | succ i ih =>
      rcases (registry_boundary (stateAt events i) (events i)).introduced b present with old | fresh
      · obtain ⟨k, lt, born⟩ := ih old
        exact ⟨k, Nat.lt_succ_of_lt lt, born⟩
      · exact ⟨i, Nat.lt_succ_self i, fresh⟩

theorem Registration.known {e : Env} {ev : Event} {r : Registry}
    (step : Registration e ev r) (ch : Nat) (call : ch ∈ r.calls) : ch < e.next := by
  cases step <;> simp_all

end SSH
