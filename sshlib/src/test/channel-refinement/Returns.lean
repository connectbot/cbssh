/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  A separate observer checks the API projection across all execution steps.
-/
import Histories

namespace SSH

def results (trace : List Observation) : List (Nat × Outcome) :=
  trace.filterMap fun obs => match obs with
    | .result n out => some (n, out)
    | _ => none

def view (t : Tick) := (t.1.results, results t.2)

def publicStep (e : Env) : Event → Tick
  | .cancel id => e.finish id .cancelled
  | .resume id => e.resume id
  | _ => (e, [])

set_option maxHeartbeats 1000000

theorem return_boundary (e : Env) (b : Bank Spec) (ev : Event) :
    view (referenceRun b (schedule e ev)).2 = view (publicStep e ev) := by
  cases ev <;>
    simp only [publicStep, schedule, Env.dispatch, Env.offer, Env.writer, Env.receipt,
      Env.updateCall, Env.failWrites, Env.incoming, Env.report, Env.enqueue,
      Env.violation, Env.close, Env.reply, Env.settle, abort, retire,
      pure, bind, Script.bind, referenceRun] <;>
    repeat' first | rfl | simp only [referenceRun] | split

end SSH
