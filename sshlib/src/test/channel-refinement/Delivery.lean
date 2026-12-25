/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  A caller with all required evidence can be descheduled arbitrarily.
  Its next opportunity to run must deliver this result unless cancelled.
-/
import Retention
import Finality

namespace SSH

def Committed (e : Env) (id : Nat) (out : Outcome) : Prop :=
  ∃ q, e.calls id = some q ∧ q.phase = .admitted ∧ q.written = true ∧
    (if q.request.want then q.decision = some out else out = .returned true)

theorem Committed.resume {e : Env} {id : Nat} {out : Outcome} (done : Committed e id out) :
    e.resume id = e.finish id out := by
  obtain ⟨q, found, admitted, written, answer⟩ := done
  cases want : q.request.want <;> simp [want] at answer <;>
    simp [Env.resume, found, admitted, written, want, answer]

theorem Committed.step {w : Abstract} {id : Nat} {out : Outcome} (done : Committed w.env id out)
    (ev : Event) (unique : ∀ q, w.env.calls id = some q → q.decision = some out →
      ∀ other, .settled id other ∉ (abstractStep w ev).2) :
    Committed (abstractStep w ev).1.env id out := by
  obtain ⟨q, found, admitted, written, answer⟩ := done
  obtain ⟨r, after, kept, decision⟩ := retention_step w ev id q found
  have origin_kept := (supported_step w ev id).1 (origin q) (by rw [found, Option.map_some])
  have req : r.request = q.request := by
    rw [after, Option.map_some] at origin_kept
    exact congrArg Prod.snd (Option.some.inj origin_kept)
  refine ⟨r, after, ?_, kept written, ?_⟩
  · rcases phases_step w ev id .admitted (by simp [phases, found, admitted]) with h | h | h
    · simpa [phases, after] using h
    · cases h.1
    · cases h.1
  · rw [req]
    split
    · rename_i want
      simp [want] at answer
      rcases decision with same | ⟨other, again⟩
      · exact same.trans answer
      · exact False.elim (unique q found answer other again)
    · simpa [*] using answer

theorem unaffected_result {e : Env} {ev : Event} {p : Projection} (ok : permits e ev p)
    (id : Nat) (waiting : e.results id = none)
    (running : ev ≠ .resume id) (cancel : ev ≠ .cancel id) : p.1 id = none := by
  rcases p with ⟨after, _ | ⟨⟨n, x⟩, _ | ⟨_, _⟩⟩⟩
  · change after = e.results at ok
    exact ok ▸ waiting
  · change _ ∧ after = put e.results n (some x) ∧ Allowed e n ev x at ok
    have ne : id ≠ n := by
      intro same
      subst n
      cases ok.2.2 <;> contradiction
    simp [ok.2.1, put, ne, waiting]
  · exact False.elim ok

theorem delivery_choice (ev : Event) (id : Nat) :
    ev = .resume id ∨ ev = .cancel id ∨ (ev ≠ .resume id ∧ ev ≠ .cancel id) := by
  cases ev with
  | resume n =>
      by_cases h : n = id
      · exact .inl (h ▸ rfl)
      · exact .inr (.inr ⟨fun eq => h (Event.resume.inj eq), by simp⟩)
  | cancel n =>
      by_cases h : n = id
      · exact .inr (.inl (h ▸ rfl))
      · exact .inr (.inr ⟨by simp, fun eq => h (Event.cancel.inj eq)⟩)
  | _ => exact .inr (.inr ⟨by simp, by simp⟩)

def Delivered (events : Nat → Event) (seen : Nat → List Observation) (id : Nat)
    (out : Outcome) (k : Nat) :=
  (events k = .resume id ∧ seen k = [.result id out]) ∨
  (events k = .cancel id ∧ seen k = [.result id .cancelled])

theorem delivery_at (w : Abstract) (ev : Event) (id : Nat) (out : Outcome)
    (done : Committed w.env id out) (waiting : w.env.results id = none) :
    (ev = .resume id ∧ (abstractStep w ev).2 = [.result id out]) ∨
    (ev = .cancel id ∧ (abstractStep w ev).2 = [.result id .cancelled]) ∨
    (abstractStep w ev).1.env.results id = none := by
  have existsCall : (w.env.calls id).isSome = true := by
    obtain ⟨q, found, _⟩ := done
    simp [found]
  rcases delivery_choice ev id with rfl | rfl | other
  · exact .inl ⟨rfl, by
      simp [abstractStep, schedule, referenceRun, done.resume, Env.finish, existsCall, waiting]⟩
  · exact .inr (.inl ⟨rfl, by
      simp [abstractStep, schedule, referenceRun, Env.finish, existsCall, waiting]⟩)
  · exact .inr (.inr (unaffected_result (published w ev) id waiting other.1 other.2))

/-- Even if intervening operations reuse the channel numbers, fail writes,
    retire sessions and shut down the connection, the next resume delivers
    the committed result unless the caller has already cancelled. -/
theorem committed_delivery (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, routedStep (actual i) (events i) = some (actual (i + 1), seen i))
    (i id : Nat) (out : Outcome) (done : Committed (actual i).env id out)
    (waiting : (actual i).env.results id = none) (j : Nat) (later : i ≤ j)
    (scheduled : events j = .resume id) :
    ∃ k, i ≤ k ∧ k ≤ j ∧ Delivered events seen id out k := by
  have core := routed_execution events actual seen start runs
  have linked := infinite_refinement events actual seen start core
  have outputs (k : Nat) : (abstractStep (stateAt events k) (events k)).2 = seen k :=
    congrArg Prod.snd (linked k).2
  rw [(linked i).1] at done waiting
  have stable (k : Nat) (le : i ≤ k) : Committed (stateAt events k).env id out := by
    induction le with
    | refl => exact done
    | @step k _ ih =>
        apply ih.step
        intro q found decided
        obtain ⟨s, earlier, answer⟩ := evidence_origin events seen outputs id (.settled id out) k
          (by simp [evidence, found, decided])
        rw [outputs]
        exact (settlement_once events actual seen start runs s id out answer).2 k earlier
  have until_resume : (stateAt events j).env.results id = none ∨
      ∃ k, i ≤ k ∧ k < j ∧ Delivered events seen id out k := by
    clear scheduled
    induction later with
    | refl => exact .inl waiting
    | @step k le ih =>
        rcases ih with pending | ⟨n, lower, upper, early⟩
        · have step := delivery_at (stateAt events k) (events k) id out (stable k le) pending
          rw [outputs] at step
          rcases step with sent | cancelled | still
          · exact .inr ⟨k, le, Nat.lt_succ_self _, .inl sent⟩
          · exact .inr ⟨k, le, Nat.lt_succ_self _, .inr cancelled⟩
          · exact .inl still
        · exact .inr ⟨n, lower, Nat.lt_succ_of_lt upper, early⟩
  rcases until_resume with pending | ⟨k, lower, upper, sent⟩
  · refine ⟨j, later, Nat.le_refl _, .inl ⟨scheduled, ?_⟩⟩
    have now := stable j later
    rw [← outputs, scheduled]
    have resume := now.resume
    obtain ⟨q, found, _⟩ := now
    simp [abstractStep, schedule, referenceRun, resume, Env.finish, found, pending]
  · exact ⟨k, lower, Nat.le_of_lt upper, sent⟩

end SSH
