/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import Pending
import Implementation

namespace SSH.Actors
open VM.Registry hiding bind put

/-- Admission chooses between creating a new generation and a silent
    rejection. No link may be created by a failed JVM insert. -/
def publication (s : Index) (e : Env) : Event → Option (Index × Event)
  | .open n r kind => do
    let (s', accepted) ← publishLink s ⟨e.next, n, r, kind, false⟩
    return (s', if accepted then .open n r kind else .idle)
  | .remoteClose n why => do
    let ev := Event.remoteClose n why
    if e.protocolError || e.disconnected.isSome then return (s, ev)
    let some l := e.byLocal n | return (s, ev)
    let s' ← unregister s l l.generation
    return (s', ev)
  | .shutdown why => do
    if e.disconnected.isSome then return (s, .shutdown why)
    let s' ← disconnect s
    return (s', .shutdown why)
  | ev => some (s, ev)

/-- Compute the registry effects of the scheduler independently of the JVM. -/
def published (e : Env) : Event → Index
  | .open n p kind =>
    if busy e n p then index e
    else index { e with live := ⟨e.next, n, p, kind, false⟩ :: e.live }
  | .remoteClose n _ =>
    if e.protocolError || e.disconnected.isSome then index e
    else match e.byLocal n with
    | some _ => index { e with live := e.live.filter (·.localId != n) }
    | none => index e
  | .shutdown _ => if e.disconnected.isSome then index e else ⟨true, [], []⟩
  | _ => index e

theorem publication_refines (e : Env) (ok : e.consistent) (ev : Event) :
    ∃ actual, publication (index e) e ev = some (published e ev, actual) ∧
      schedule e actual = schedule e ev := by
  cases ev <;> try exact ⟨_, rfl, rfl⟩
  case «open» n peer kind =>
    let l : Link := ⟨e.next, n, peer, kind, false⟩
    by_cases h : busy e n peer = true
    · refine ⟨.idle, ?_, ?_⟩
      · rw [publication, publish_link, declined e l h, published, if_pos h]
        rfl
      · simp only [schedule, if_pos (show (e.disconnected.isSome ||
          e.live.any (fun l => l.localId == n || l.peer == peer)) = true from h)]
    · refine ⟨.open n peer kind, ?_, rfl⟩
      rw [publication, publish_link, admitted e l h, published, if_neg h]
      rfl
  case remoteClose n why =>
    refine ⟨.remoteClose n why, ?_, rfl⟩
    simp only [publication, published]
    split
    · rfl
    · cases found : e.byLocal n with
      | none => rfl
      | some l =>
        have localEq : l.localId = n := by simpa using List.find?_some found
        have removed := unregistered e ok l (List.mem_of_find?_eq_some found)
        rw [localEq] at removed
        simp [removed]
  case shutdown why =>
    refine ⟨.shutdown why, ?_, rfl⟩
    simp only [publication, published, disconnected]
    split <;> rfl

theorem mark_close (e : Env) (ch : Nat) :
    index { e with live := e.live.map (fun l => if l.generation == ch then { l with sentClose := true } else l) }
      = index e := by
  simp only [index, List.map_map]
  congr 1 <;> rw [List.map_inj_left] <;> intro l _ <;>
    simp only [Function.comp_apply] <;> split <;> rfl

theorem resume_index (e : Env) (i : Nat) : index (e.resume i).1 = index e := by
  simp only [Env.resume, Env.finish]
  repeat' first | rfl | split

set_option maxHeartbeats 1800000 in
theorem index_follows (w : Abstract) (ev : Event) :
    index (abstractStep w ev).1.env = published w.env ev := by
  change index (referenceRun w.bank (schedule w.env ev)).2.1 = _
  cases ev <;>
    simp only [schedule, published, busy, Env.dispatch, Env.offer, Env.writer, Env.receipt,
      Env.finish, Env.updateCall, Env.failWrites, Env.incoming, Env.report, Env.enqueue,
      Env.violation, Env.close, Env.reply, Env.settle, abort, retire, pure, bind, Script.bind,
      Id.run, referenceRun] <;>
    repeat' first
      | rfl
      | exact resume_index _ _
      | exact mark_close _ _
      | simp only [referenceRun]
      | split
  all_goals simp_all only [reduceCtorEq]

end SSH.Actors
