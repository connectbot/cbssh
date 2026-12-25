/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Track promise identities independently of caller results. A caller may
  leave before the writer selects a packet or the peer answers it.
-/
import Cancellation

namespace SSH

abbrev Slots := Bank (Option Nat)

def owner : Obligation → Option Nat
  | .free => none
  | .reserved t | .owed t => some t.id

def slots (b : Bank Spec) : Slots := fun ch => owner (b ch).queue

def settlements (seen : List Observation) : List (Nat × Outcome) :=
  seen.filterMap fun
    | .settled id value => some (id, value)
    | _ => none

theorem slot_put (b : Bank Spec) (ch : Nat) (s : Spec) :
    slots (put b ch s) = put (slots b) ch (owner s.queue) := by
  funext i
  by_cases h : i = ch <;> simp [slots, put, h]

theorem slot_write (b : Bank Spec) (ch : Nat) :
    slots (put b ch ((b ch).step .write).1) = slots b := by
  rw [slot_put]
  have same : owner ((b ch).step .write).1.queue = slots b ch := by
    cases q : (b ch).queue <;> simp [Spec.step, q, owner, slots]
  rw [same, put_same]

abbrev SlotSnapshot := Slots × Bank (Option Phase) × List (Nat × Outcome)

def snapshot (r : Bank Spec × Tick) : SlotSnapshot :=
  (slots r.1, phases r.2.1.calls, settlements r.2.2)

/-- A settled promise is either removed from an existing slot or created
    and failed within one unsuccessful attempt to enqueue. -/
inductive SlotMove (w : Abstract) : SlotSnapshot → Prop
  | idle (post) : SlotMove w (slots w.bank, post, [])
  | clear (ch post) : SlotMove w (put (slots w.bank) ch none, post, [])
  | claim (ch id post)
      (ready : phases w.env.calls id = some .selected) (admitted : post id = some .admitted)
      (address : (w.env.calls id).map Invocation.channel = some ch) :
      SlotMove w (put (slots w.bank) ch (some id), post, [])
  | discharge (ch id out post) (pending : slots w.bank ch = some id) :
      SlotMove w (put (slots w.bank) ch none, post, [(id, out)])
  | rejected (id c post)
      (ready : phases w.env.calls id = some .selected) (failed : post id = some (.failed c)) :
      SlotMove w (slots w.bank, post, [(id, .failed c)])

set_option maxHeartbeats 1400000

theorem abort_move (w : Abstract) (e : Env) (ch c : Nat) (peer : Bool) :
    SlotMove w (snapshot (referenceRun w.bank (abort e ch c peer))) := by
  cases q : (w.bank ch).queue <;>
    simp [snapshot, abort, referenceRun, Spec.step, q, Env.settle, settlements,
      put_same, slot_put, owner] <;>
    first | exact .idle _ | exact .discharge _ _ _ _ (by simp [slots, q, owner])

theorem answer_move (w : Abstract) (n : Nat) (ok : Bool) :
    SlotMove w (snapshot (referenceRun w.bank (w.env.reply n ok))) := by
  simp only [Env.reply, pure, bind, Script.bind]
  split
  · split
    · exact .idle _
    next =>
      rename_i link _ _
      cases q : (w.bank link.generation).queue <;>
        simp [snapshot, referenceRun, Spec.step, q, Env.settle, Env.violation, settlements,
          put_same, slot_put, owner] <;>
        first | exact .idle _ | exact .discharge _ _ _ _ (by simp [slots, q, owner])
  · exact .idle _

theorem offer_move (w : Abstract) (id : Nat) (q : Invocation) (l : Link) (err : Option Nat)
    (found : w.env.calls id = some q) (selected : q.phase = .selected) :
    SlotMove w (snapshot (referenceRun w.bank (w.env.offer id q l err))) := by
  have ready : phases w.env.calls id = some .selected := by simp [phases, found, selected]
  simp only [Env.offer, pure, bind, Script.bind]
  rw [referenceRun]
  rcases offer_cases (w.bank q.channel) q.request id with refuse | ⟨free, ok⟩
  · simp only [refuse, referenceRun, put_same]
    exact .idle _
  rw [ok]
  cases err with
  | none =>
      cases want : q.request.want <;> cases hw : w.env.writerFailure <;>
        simp [Env.enqueue, Env.updateCall, hw, referenceRun, snapshot, put_same, slot_put,
          owner, settlements] <;>
        first
          | exact .idle _
          | exact .claim _ _ _ ready (by simp [phases, put, found]) (by simp [found])
  | some c =>
      cases want : q.request.want with
      | false =>
          simp [referenceRun, put_same]
          exact .idle _
      | true =>
          simp [referenceRun, abort, Spec.step, put]
          rw [restore _ _ _ (free want)]
          exact .rejected _ _ _ ready (by simp [phases, Env.settle, Env.updateCall, put, found])

theorem dispatch_move (w : Abstract) (id : Nat) (err : Option Nat) :
    SlotMove w (snapshot (referenceRun w.bank (w.env.dispatch id err))) := by
  simp only [Env.dispatch, pure, bind, Script.bind]
  repeat' first | exact .idle _ | split
  apply offer_move
  · assumption
  · simp_all

theorem slot_boundary (w : Abstract) (ev : Event) :
    SlotMove w (slots (abstractStep w ev).1.bank, phases (abstractStep w ev).1.env.calls,
      settlements (abstractStep w ev).2) := by
  change SlotMove w (snapshot (referenceRun w.bank (schedule w.env ev)))
  cases ev with
  | dispatch => exact dispatch_move _ _ _
  | writer =>
      simp only [schedule, Env.writer, pure, bind, Script.bind]
      repeat' first | split | simp only [referenceRun, slot_write, snapshot] | exact .idle _
  | reply =>
      simp only [schedule]
      split
      · exact .idle _
      · exact answer_move _ _ _
  | remoteClose | retire =>
      simp only [schedule, retire] <;>
        repeat' first | split | exact abort_move _ _ _ _ _ | exact .idle _
  | _ =>
      simp only [schedule, Env.incoming, Env.report, Env.enqueue,
        Env.resume, Env.close, Env.receipt, Env.finish, pure, bind, Script.bind, Id.run] <;>
        repeat' first
          | split
          | simp only [referenceRun, snapshot, Spec.step, put_same, slot_put]
          | exact .idle _
          | exact .clear _ _

def SlotTargets (s : Slots) (calls : Calls) :=
  ∀ ch id, s ch = some id → (calls id).map Invocation.channel = some ch

theorem SlotMove.targets {w : Abstract} {v : SlotSnapshot} (move : SlotMove w v)
    (before : SlotTargets (slots w.bank) w.env.calls) :
    SlotTargets v.1 w.env.calls := by
  intro ch id held
  cases move <;> simp only at held
  case claim target caller _ _ _ address =>
    unfold put at held
    split at held
    · rename_i h
      cases h
      cases held
      exact address
    · exact before ch id held
  all_goals
    first
      | exact before ch id held
      | simp [put] at held
        exact before ch id held.2

theorem slot_targets (events : Nat → Event) (i : Nat) :
    SlotTargets (slots (stateAt events i).bank) (stateAt events i).env.calls := by
  induction i with
  | zero => intro _ _ held; cases held
  | succ i ih =>
      intro ch id pending
      have assigned := (slot_boundary (stateAt events i) (events i)).targets ih ch id pending
      obtain ⟨q, call, eq⟩ := Option.map_eq_some_iff.mp assigned
      have stable := (supported_step (stateAt events i) (events i) id).1 (origin q)
        (by rw [call, Option.map_some])
      obtain ⟨next, after, same⟩ := Option.map_eq_some_iff.mp stable
      exact Option.map_eq_some_iff.mpr
        ⟨next, after, (congrArg Prod.fst same).trans eq⟩

end SSH
