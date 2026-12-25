/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Projection used only for differential testing. It never supplies a premise
  to the refinement proofs. The JVM driver reads the concrete post-state.
-/
import Samples
namespace VM.Sample

def render : Word → String
  | .nil => "-"
  | .i x | .l x => toString x
  | .integer (some x) => toString x
  | .obj n => "o" ++ toString n
  | .queue xs | .snapshot xs => "[" ++ String.intercalate "," (xs.map toString) ++ "]"
  | .localsMap xs =>
    "{" ++ String.intercalate "," (xs.map fun (k, v) => toString k ++ "=" ++ toString v) ++ "}"
  | .peersMap xs =>
    "{" ++ String.intercalate "," (xs.map fun (k, v) => toString k ++ "=" ++ toString v) ++ "}"
  | _ => "BAD"

def result : Exit → String
  | .done => "ok"
  | .returns x => render x
  | .raises .state => "state"
  | .raises .ssh => "ssh"
  | .raises .cancelled => "cancelled"

def after (value : Word) (key : Field) : Effect → Word
  | .put f v => if f == key then v else value
  | .call .removeFirst _ =>
    match value with | .queue xs => .queue xs.tail | _ => value
  | .call .putLocal [.i k, .obj v] =>
    match value with
    | .localsMap xs => .localsMap ((k, v) :: xs.filter (·.1 != k))
    | _ => value
  | .call .putPeer [.i k, .i v] =>
    match value with
    | .peersMap xs => .peersMap ((k, v) :: xs.filter (·.1 != k))
    | _ => value
  | .call .removeLocal [.i k] =>
    match value with | .localsMap xs => .localsMap (xs.filter (·.1 != k)) | _ => value
  | .call .removePeer [.i k] =>
    match value with | .peersMap xs => .peersMap (xs.filter (·.1 != k)) | _ => value
  | .call .clearLocals _ => if key == .entriesByLocalRecipient then .localsMap [] else value
  | .call .clearPeers _ => if key == .localRecipientByRemoteRecipient then .peersMap [] else value
  | _ => value

def state (fields : Heap) (log : List Effect) : String :=
  let observed := fields.filter fun (f, _) => f != .caller && f != .ready
  String.intercalate "/" (observed.map fun (k, v) =>
    render (log.foldl (fun w e => after w k e) v))

def bits (xs : List Word) := String.intercalate "/" (xs.map render)

-- The JVM can see the fields of PacketIO, the pending halves and the gate
-- even though dispatch to the corresponding final classes is not mockable.
def events (input : Input) (log : List Effect) : List String := Id.run do
  let mut seen := []
  let mut out := []
  for e in log do
    seen := seen ++ [e]
    match e with
    | .call .complete args =>
        out := out ++ ["complete/" ++ bits args ++ "@" ++ state input.fields seen]
    | .call .isActive _ | .call .ensureActive _ => out := out ++ ["active"]
    | .call .invokeReady _ => out := out ++ ["ready"]
    | .call .setPeer [_, r] => out := out ++ ["bound/" ++ render r]
    | .call .destroyAead [x] | .call .destroyCipher [x] | .call .destroyMac [x] =>
        out := out ++ ["destroy/" ++ render x]
    | .call .enableSendAead [_, a] => out := out ++ ["send/" ++ render a]
    | .call .enableReceiveAead [_, a] => out := out ++ ["receive/" ++ render a]
    | .call .enableSendEncryption (_ :: args) => out := out ++ ["send/" ++ bits args]
    | .call .enableReceiveEncryption (_ :: args) => out := out ++ ["receive/" ++ bits args]
    | .call .installOutbound _ => out := out ++ ["send/o1"]
    | .call .installInbound _ => out := out ++ ["receive/o2"]
    | .call .enableSendCompression [_, .obj c, b] =>
        out := out ++ ["sendCompression/" ++ bits [.obj c, b]]
    | .call .enableReceiveCompression [_, .obj c, b] =>
        out := out ++ ["receiveCompression/" ++ bits [.obj c, b]]
    | .call .resetSendSequenceNumber _ => out := out ++ ["sendReset"]
    | .call .resetReceiveSequenceNumber _ => out := out ++ ["receiveReset"]
    | .call .completeKex _ => out := out ++ ["release"]
    | _ => pure ()
  return out

def observe (p : List Op) (name : String) (args : List Int) : Option String := do
  let i ← input name args
  let o ← invoke p i.fields i.args
  return String.intercalate "\t" [result o.exit, state i.fields o.effects,
    String.intercalate "," (events i o.effects)]

def report (program : String → Option (List Op)) : IO Unit := do
  let stdin ← IO.getStdin
  repeat
    let line ← stdin.getLine
    if line.isEmpty then break
    let name :: args := line.trim.splitOn " " | throw (IO.userError "missing method")
    let some p := program name | throw (IO.userError name)
    let some xs := args.mapM String.toInt? | throw (IO.userError line)
    let some row := observe p name xs | throw (IO.userError ("stuck: " ++ line))
    IO.println (line.trim ++ "\t" ++ row)

end VM.Sample
