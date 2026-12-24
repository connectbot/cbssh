(* Export the typed initial game with the same front end and library as the prover.
   This helper is linked only inside the temporary CryptoVerif build. Reject syntax
   outside the subset exercised by the SSH witnesses, even on an unused branch. *)
open Types

let str s = Printf.sprintf "%S" s
let array xs = "[" ^ String.concat "," xs ^ "]"
let node tag args = array (str tag :: args)
let many f xs = array (List.map f xs)
let name x n = str (if n = 0 then x else x ^ "#" ^ string_of_int n)
let id x = name x.sname x.vname
let index i = name i.ri_sname i.ri_vname
let bind x = node "bind" [id x; many index x.args_at_creation]
let fresh x body = node "new" [bind x; str x.btype.tname; body]
let symbol f = match f.f_cat with
  | Tuple -> "@tuple" | Equal -> "=" | If -> "if_fun"
  | Std -> f.f_name
  | _ -> failwith ("Unsupported operator " ^ f.f_name)

let rec term t = match t.t_desc with
  | Var (x, args) -> reference (x, args)
  | ReplIndex i -> node "index" [index i]
  | FunApp (f, args) -> node "apply" [str (symbol f); many term args]
  | TestE (c, a, b) -> node "if" [term c; term a; term b]
  | FindE (xs, b, Nothing) -> find term xs (term b)
  | LetE (p, x, a, b) -> node "let" [pattern p; term x; term a; Option.fold ~none:blocked ~some:term b]
  | ResE (x, a) -> fresh x (term a)
  | EventE (t, a) -> event t (term a)
  | _ -> failwith "Unsupported term in SSH model"
and reference (x, args) = node "var" [id x; many term args]
and pattern = function
  | PatVar x -> bind x
  | PatTuple (f, ps) -> node "match" [str (symbol f); many pattern ps]
  | PatEqual t -> node "equal" [term t]
and find : 'a. ('a -> string) -> 'a findbranch list -> string -> string =
  fun emit xs otherwise -> match xs with
  | [indices, defined, condition, body] ->
      let pair (x, i) = array [bind x; index i] in
      node "find" [many pair indices; many reference defined; term condition; emit body; otherwise]
  | _ -> failwith "Expected a single find branch"
and event t body = match t.t_desc with
  (* The front end adds an implicit replication tuple before the declared arguments. *)
  | FunApp ({ f_cat = Event; f_name; _ }, _ :: args) ->
      node "event" [str f_name; many term args; body]
  | _ -> failwith "Expected a declared event"
and blocked = "[\"yield\"]"

let rec input p = match p.i_desc with
  | Nil -> node "done" []
  | Par (a, b) -> node "parallel" [input a; input b]
  | Repl (i, a) -> node "repeat" [index i; input a]
  | OracleDecl (o, ps, a) -> node "oracle" [str o.ooracle.oname; many pattern ps; action a]
and action p = match p.p_desc with
  | Yield -> blocked
  | Restr (x, a) -> fresh x (action a)
  | Test (c, a, b) -> node "if" [term c; action a; action b]
  | Find (xs, b, Nothing) -> find action xs (action b)
  | Return (xs, next) -> node "return" [many term xs; input next]
  | Let (p, x, a, b) -> node "let" [pattern p; term x; action a; action b]
  | EventP (t, a) -> event t (action a)
  | Insert (table, xs, a) -> node "insert" [str table.tblname; many term xs; action a]
  | _ -> failwith "Unsupported action in SSH model"

let () =
  Settings.front_end := Settings.Oracles;
  Settings.lib_name := (if Sys.argv.(1) = "default" then [] else [Sys.argv.(1)]);
  match Syntax.read_file Sys.argv.(2) with
  | _, _, _, _, [], _, _, SingleProcess p, _ ->
      let p = Terms.move_occ_process p in
      Check.check_def_process_main p;
      print_endline (input p)
  | _ -> failwith "Expected one SSH process without additional restrictions"
