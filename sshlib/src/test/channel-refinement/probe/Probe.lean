/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Exercise the decoder and interpreter independently of the abstract step.
  Bit masks include states that normal admissions cannot reach.
-/
import Compiled
open SSH SSH.Jvm

def renderWord : Word → String
  | .nil => "null"
  | .promise n => s!"p{n}"
  | .bit b => s!"bit{b}"
  | .boxed b => s!"boxed{b}"
  | .sink => "sink"
  | .report n => s!"report{n}"
  | .cause n => s!"cause{n}"
  | x => s!"BAD:{reprStr x}"

def snapshot (x : Fields) : String :=
  String.intercalate "," [renderWord (reference .promise x.pending),
    toString x.issued, toString x.starting, toString x.started]

def callback (c : Call) : String :=
  String.intercalate "/" [renderWord c.receiver, renderWord c.argument,
    toString c.exceptional, snapshot c.fields]

def showRow (label : String) (r : Option Result) : IO Unit := do
  let some v := r | throw (IO.userError s!"stuck: {label}")
  IO.println (String.intercalate "\t" [label, snapshot v.fields,
    (v.value.map renderWord).getD "void", String.intercalate "|" (v.calls.map callback)])

def main : IO Unit := do
  showRow "new" (invoke compiled.init {} [.self])
  for n in List.range 16 do
    let f : Fields := ⟨if n.testBit 0 then some 1 else none,
      n.testBit 1, n.testBit 2, n.testBit 3⟩
    showRow s!"has/{n}" (invoke compiled.inspect f [.self])
    showRow s!"owner/{n}" (invoke compiled.issuedOwner f [.self])
    showRow s!"write/{n}" (execute compiled f .write)
    for success in [false, true] do
      showRow s!"reply/{n}/{success}" (execute compiled f (.reply success))
    showRow s!"abort/{n}" (execute compiled f (.abort 9))
    showRow s!"guarded/{n}" (execute compiled f (.abort 9 true))
    let names := ["exec", "shell", "subsystem", "signal", "EXEC", "exec\x00", "exec ", "", "shell界", "type"]
    for (name, i) in names.zipIdx do
      for id in [0, 1, 2] do
        let arg := if id == 0 then none else some id
        showRow s!"admit/{n}/{i}/{id}" (execute compiled f (.offer (kindOf name) arg))
  for want in [false, true] do
    for sess in [false, true] do
      for id in [0, 1, 2] do
        let arg := if id == 0 then none else some id
        showRow s!"exit/{want}/{sess}/{id}" (execute compiled {} (.incoming want sess arg))
  for same in [false, true] do
    for active in [false, true] do
      for ready in [false, true] do
        if !same || active == ready then
          showRow s!"guard/{same}/{active}/{ready}" (currentSession compiled same active ready)
