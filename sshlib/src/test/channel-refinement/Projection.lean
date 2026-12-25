/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import Ledger

namespace SSH

set_option maxHeartbeats 1600000

theorem restore (b : Bank Spec) (ch : Nat) (s : Spec) (empty : (b ch).queue = .free) :
    put (put b ch s) ch { b ch with queue := .free } = b := by
  funext i
  by_cases h : i = ch
  · subst i
    simp [put, ← empty]
  · simp [put, h]

theorem offer_cases (s : Spec) (r : Request) (id : Nat) :
    let offer := s.step (.offer (kindOf r.name) (if r.want then some id else none))
    offer = (s, .refuse) ∨ ((r.want = true → s.queue = .free) ∧
      offer = ((if r.want then { s with queue := .reserved ⟨id, kindOf r.name⟩ } else s), .enqueue)) := by
  cases r.want <;> cases h : s.queue <;> cases hw : s.winner <;> simp [Spec.step, h, hw] <;>
    split <;> simp

theorem active_dispatch (w : Abstract) (id : Nat) (err : Option Nat) (q : Invocation)
    (call : w.env.calls id = some q) (l : Link) (link : w.env.byHandle q.channel = some l)
    (enabled : q.phase = .selected) (live : w.env.disconnected = none)
    (session : l.session = true) (ready : w.env.closeRequested q.channel = false) :
    tracks w (referenceRun w.bank (w.env.dispatch id err)) := by
  have mem := List.mem_of_find?_eq_some link
  have same : l.generation = q.channel := by simpa using List.find?_some link
  simp only [Env.dispatch, Env.offer, call, enabled, live, link, session, ready,
    pure, bind, Script.bind]
  simp only [bne_self_eq_false, Option.isSome_none, Bool.false_or, Bool.not_true,
    Bool.false_eq_true, ↓reduceIte]
  rw [referenceRun]
  rcases offer_cases (w.bank q.channel) q.request id with refuse | ⟨free, ok⟩
  · simp only [refuse, referenceRun, put_same]
    exact fun _ => ⟨live, .idle⟩
  rw [ok]
  cases err with
  | none =>
      intro _
      refine ⟨live, ?_⟩
      have accepted (obs) := Change.dispatch (a := ledger w.bank w.env) (seen := obs) l id q.request mem
        (by simpa only [ledger, same] using free)
      cases want : q.request.want <;> cases h : w.env.writerFailure <;>
        simpa [referenceRun, Ledger.dispatch, Ledger.push, Ledger.store, ledger,
          Env.updateCall, Env.enqueue, want, h, same, put_same] using accepted _
  | some cause =>
      cases want : q.request.want with
      | false =>
          simp [referenceRun, put_same]
          exact fun _ => ⟨live, .idle⟩
      | true =>
          simp [referenceRun, abort, Spec.step, put, tracks]
          rw [restore _ _ _ (free want)]
          exact fun _ => ⟨live, .idle⟩

theorem active_writer (w : Abstract) :
    tracks w (referenceRun w.bank w.env.writer) := by
  by_cases busy : (w.env.active.isSome || w.env.writerFailure.isSome) = true
  · simp [Env.writer, busy, pure]
    exact fun h => ⟨h, .idle⟩
  have enabled : w.env.writerFailure = none := by simp at busy; exact busy.2
  cases head : w.env.queue with
  | nil =>
      simp [Env.writer, busy, pure, bind, Script.bind, head]
      exact fun h => ⟨h, .idle⟩
  | cons p rest =>
      have sent := Change.writing (a := ledger w.bank w.env) (seen := [.writing p])
        p rest enabled head (by simp)
      cases p with
      | request ch peer id req =>
          cases want : req.want <;>
            simp [Env.writer, busy, pure, bind, Script.bind, head, want, referenceRun, tracks] <;>
            intro h <;> refine ⟨h, ?_⟩ <;>
            simpa [Ledger.write, Ledger.store, ledger, want] using sent
      | answer =>
          simp [Env.writer, busy, pure, bind, Script.bind, head, referenceRun, tracks]
          exact fun h => ⟨h, sent⟩

theorem answer_sent (a : Ledger) (obs : List Observation) (peer : Nat) (b : Bool)
    (live : ¬a.failure.isSome = true) :
    Change a obs { a with queue := a.queue ++ [.answer peer b] } := by
  simpa [Ledger.push, live] using Change.answer (a := a) (seen := obs) peer b

theorem active_incoming (w : Abstract) (n : Nat) (want : Bool) (report : Option Nat) :
    tracks w (referenceRun w.bank (w.env.incoming n want report)) := by
  simp only [Env.incoming, Env.report, Env.enqueue, Env.violation,
    pure, bind, Script.bind, tracks]
  repeat' first
    | exact fun h => ⟨h, .idle⟩
    | simp only [referenceRun, Spec.step, put_same]
    | split
  all_goals
    intro h
    refine ⟨h, ?_⟩
    apply answer_sent <;> assumption

theorem dispatch_projection (w : Abstract) (id : Nat) (err : Option Nat) :
    tracks w (referenceRun w.bank (w.env.dispatch id err)) := by
  cases call : w.env.calls id with
  | none =>
      simp [Env.dispatch, call, pure]
      exact fun h => ⟨h, .idle⟩
  | some q =>
      by_cases disabled : (q.phase != .selected || w.env.disconnected.isSome) = true
      · simp [Env.dispatch, call, disabled, pure]
        exact fun h => ⟨h, .idle⟩
      cases found : w.env.byHandle q.channel with
      | none =>
          simp [Env.dispatch, call, disabled, found, pure, bind, Script.bind]
          exact fun h => ⟨h, .idle⟩
      | some l =>
          by_cases unavailable : (!l.session || w.env.closeRequested q.channel) = true
          · simp [Env.dispatch, call, disabled, found, unavailable, pure, bind, Script.bind]
            exact fun h => ⟨h, .idle⟩
          simp at disabled unavailable
          exact active_dispatch w id err q call l found disabled.1 disabled.2 unavailable.1 unavailable.2

theorem remove_link (a : Ledger) (obs : List Observation) (l : Link) (n c : Nat)
    (found : a.live.find? (·.localId == n) = some l) :
    Change a obs { a with
      live := a.live.filter (·.localId != n)
      bank := put a.bank l.generation ((a.bank l.generation).step (.abort c true)).1 } := by
  have number : l.localId = n := by simpa using List.find?_some found
  subst n
  exact .remoteClose l c (List.mem_of_find?_eq_some found)

theorem ledger_boundary (w : Abstract) (ev : Event) :
    tracks w (referenceRun w.bank (schedule w.env ev)) := by
  cases ev with
  | dispatch id err => exact dispatch_projection w id err
  | writer => exact active_writer w
  | incoming n want report =>
      simp only [schedule]
      split
      · exact fun h => ⟨h, .idle⟩
      · exact active_incoming w n want report
  | _ =>
      simp only [schedule, tracks, Env.close, Env.finish, Env.resume, Env.report,
        Env.receipt, Env.failWrites, Env.updateCall, Env.reply, Env.violation, Env.settle,
        abort, retire, pure, bind, Script.bind, referenceRun] <;>
        repeat' first
          | exact fun h => ⟨h, .idle⟩
          | exact fun h => ⟨h, .open _ _ _⟩
          | exact fun h => ⟨h, .localClose _⟩
          | exact fun h => ⟨h, .fail _⟩
          | exact fun h => ⟨h, .reply _ _⟩
          | simp only [referenceRun]
          | split
      all_goals
        intro h
        first
          | refine ⟨h, ?_⟩
            apply remove_link <;> assumption
          | simp_all

end SSH
