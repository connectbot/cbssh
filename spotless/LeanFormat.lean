/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Use Lean's pretty-printer for horizontal spacing. Its line wrapping can
  change the parse of proofs, so retain the author's layout and reparse
  every edit before writing any file.
-/
import Lean

open Lean

-- Lean 4.22 sometimes joins "let(" or "]do" and separates string interpolation.
private def spacing (left right : String) (separated : Bool) : String :=
  if left.isEmpty || left == "(" || left == "s!" || (left == "{" && right == "}") ||
      (right.startsWith "}" && right != "}") then ""
  else if right == "do" || right == "|" || left == "let" || left == "rcases" then " "
  else if separated then " " else ""

private def formatFile (env : Environment) (name source : String) : IO String := do
  let tree ← Parser.testParseModule env name source
  let ctx : Core.Context := { fileName := name, fileMap := FileMap.ofString source }
  -- Discard comments only in the printer's copy. Every token, comment and
  -- literal in the output comes from the original source.
  let syntaxOnly := tree.raw.rewriteBottomUp (Syntax.setInfo .none)
  let printModule := PrettyPrinter.format Parser.Module.module.formatter syntaxOnly
  let (layout, _) ← printModule.toIO ctx { env }
  let mut printed := layout.pretty.toSubstring
  let mut output := ""
  let mut pos : String.Pos := 0
  let mut previous := ""
  for token in tree.raw.topDown (firstChoiceOnly := true) do
    unless token.isAtom || token.isIdent do continue
    let some part := token.getSubstring? false false | continue
    if part.isEmpty then continue
    let word := part.toString
    let next := printed.trimLeft
    let some rest := next.dropPrefix? part
      | throw (IO.userError s!"{name}: pretty-printer disagrees at {word}")
    let gap := source.extract pos part.startPos
    -- Leave the indentation after the last newline in a whitespace gap.
    let separator :=
      if gap.all (· == ' ') then spacing previous word (next.startPos != printed.startPos)
      else if gap.trim.isEmpty then gap.replace " " "" ++ gap.takeRightWhile (· == ' ')
      else gap
    output := output ++ separator ++ word
    previous := word
    pos := part.stopPos
    printed := rest
  unless printed.trim.isEmpty do
    throw (IO.userError s!"{name}: unexpected tokens from pretty-printer")
  let result := (output ++ source.extract pos source.endPos).trimRight ++ "\n"
  if result != source then
    unless tree == (← Parser.testParseModule env name result) do
      throw (IO.userError s!"{name}: formatting changed the syntax tree")
  return result

-- Exercise an unformatted input in CI even when every checked-in file is clean.
private def checkExample (env : Environment) : IO Unit := do
  let source := "def pairs:IO Unit:=do\n  for n in [0,1] do\n    let (a,b):=(n,n+1)\n"
  let expected := "def pairs : IO Unit := do\n  for n in [0, 1] do\n    let (a, b) := (n, n + 1)\n"
  let lastLine := "    IO.println s!\"{a},{b}\" -- keep,a,b\n"
  let format := formatFile env "<formatter example>"
  let result ← format (source ++ lastLine)
  unless result == expected ++ lastLine && (← format result) == result do
    throw (IO.userError "Lean spacing or idempotence check failed")

def main (args : List String) : IO UInt32 := do
  unless Lean.versionString == "4.22.0" do
    throw (IO.userError s!"Expected Lean 4.22.0, got {Lean.versionString}")
  let mode :: files := args | throw (IO.userError "Missing formatting mode")
  unless (mode == "--apply" || mode == "--check") && !files.isEmpty do
    throw (IO.userError "Usage: lean --run spotless/LeanFormat.lean (--apply | --check) FILE...")
  -- Parse without loading generated modules or executing the files. The
  -- only project syntax extension is the tactic in bytecode/Semantics.lean.
  let env ← importModules #[{ module := `Init }] {} (loadExts := true)
  let (env, log) ← Elab.process "syntax \"bounds\" : tactic" env {}
  if log.hasErrors then throw (IO.userError "Cannot register bounds syntax")
  if mode == "--check" then checkExample env
  let mut edits := #[]
  for name in files do
    let source ← IO.FS.readFile name
    -- Parser offsets refer to LF-normalized input, even on a CRLF checkout.
    let normalized := source.crlfToLf
    let formatted ← formatFile env name normalized
    let result := if source == normalized then formatted else formatted.replace "\n" "\r\n"
    if result != source then edits := edits.push (name, result)
  if edits.isEmpty then return 0
  if mode == "--check" then
    for (name, _) in edits do IO.eprintln s!"{name} needs formatting"
    IO.eprintln "Run ./gradlew leanFormatApply"
    return 1
  for (name, result) in edits do IO.FS.writeFile name result
  return 0
