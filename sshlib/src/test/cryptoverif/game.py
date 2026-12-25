"""Execute bounded honest calls on CryptoVerif's typed initial game.

Values are symbolic constructor terms. CryptoVerif performs the security
proofs separately. The interpreter supports the subset used by the SSH models.
"""
from collections import Counter
import json
import shutil
import subprocess


def build_reader(root, source):
    # Use the same native modules as the pinned prover, in link order, without its CLI.
    modules = (root / "build").read_text().split('SRC="', 1)[1].split('"', 1)[0].split()
    objects = ["src/" + m[:-3] + ".cmx" for m in modules if m.endswith(".ml") and m != "main.ml"]
    shutil.copyfile(source, root / "read_game.ml")
    subprocess.run(["ocamlopt", "-I", "+unix", "-I", "+str", "-I", "src", "-o", "read_game",
                    "unix.cmxa", "str.cmxa", *objects, "read_game.ml"], cwd=root, check=True, timeout=60)


def read_game(root, library, model):
    output = subprocess.run(["./read_game", library, model], cwd=root, check=True,
                            stdout=subprocess.PIPE, timeout=20)
    return json.loads(output.stdout)


class Blocked(ValueError):
    """A guard or pattern prevented the expected oracle from returning."""

    def __init__(self, game, oracle):
        self.game, self.oracle = game, oracle
        super().__init__(f"{game}: {oracle} did not return")


def boolean(value):
    if type(value) is not bool:
        raise ValueError("Non-boolean guard in CryptoVerif replay")
    return value


def apply(name, args):
    """Constructor and destructor equations used on the honest path."""
    match name, args:
        case "true", []:
            return True
        case "false", []:
            return False
        case "=", [a, b]:
            return a == b
        case "if_fun", [condition, a, b]:
            return a if boolean(condition) else b
        case ("Z" | "size"), [bytes() as data]:
            return bytes(len(data))
        case "unpad", [("padr", body, _)]:
            return ("injbot", body)
        case "exp", [("exp", "g", x), y]:
            return ("shared", frozenset((x, y)))
        case "encap_r", [("kempkgen", seed), coins]:
            return ("kempair", ("kemsecret", seed, coins), ("encapsulation", seed, coins))
        case "decap", [("encapsulation", seed, coins), ("kemskgen", private)] if seed == private:
            return ("injbotkem", ("kemsecret", seed, coins))
        case "check", [block, ("spkgen", public), ("sign_r", signed, ("sskgen", private), _)]:
            return public == private and block == signed
        case "kdf", [("string_K", k), h, sid]:
            # The handshake assumes a joint PRF. Associate each output with
            # its context, leaving expansion to the separate schedule game.
            return ("tuplefinal", *(("output", k, h, label, sid) for label in "ABCDEF"), "rest")
        case "openPacket", [("seal", body, a, k, n), header, key, nonce] if (a, k, n) == (header, key, nonce):
            return ("ok", body)
        case "openPacket", _:
            return "bottom"
        case ("A" | "B" | "C" | "D" | "E" | "F" | "first" | "switchAt" | "newKeys" | "newKeysHeader"
              | "Ok" | "g" | "client_proposal" | "server_proposal" | "null_string" | "tag_kex_init"
              | "tag_kexhybrid_init" | "tag_kexhybrid_reply" | "tag_newkeys"), []:
            return name
        case ("seed" | "extension" | "derive" | "counter" | "position" | "seal" | "skp" | "spkgen" | "sskgen"
              | "concatm" | "concatKEXINIT" | "padr" | "exp" | "kempkgen" | "kemskgen" | "client_init"
              | "server_reply" | "dPRF" | "exchange_prefix" | "string_K" | "digest" | "block_of_hash"
              | "sign_r" | "concatKEXHYBRIDREPLY" | "@tuple" | "Leak"), _:
            return (name, *args)
        case _:
            raise ValueError(f"Unsupported function in CryptoVerif replay: {name}")


class Game:
    """A deterministic schedule. A return enables only its actual continuations."""

    def __init__(self, tree, name, samples, *, random_scope=None):
        self.name = name
        self.samples = samples
        self.random_scope = name if random_scope is None else random_scope
        self.failed_tests = []
        self.events = []
        self.calls = []
        self.trusted = []
        self.variables = {}
        self.enabled = {}
        self.counts = Counter()
        self._enable(tree, {})

    def _enable(self, tree, scope, repeat=None):
        match tree:
            case ["done"]:
                return
            case ["parallel", a, b] if repeat is None:
                self._enable(a, scope)
                self._enable(b, scope)
            case ["repeat", index, child] if repeat is None:
                self._enable(child, scope, index)
            case ["oracle", name, patterns, body] if name not in self.enabled:
                self.enabled[name] = scope, repeat, patterns, body
            case _:
                raise ValueError(f"{self.name}: unsupported or ambiguous oracle declaration")

    def call(self, name, *inputs):
        if name not in self.enabled:
            raise ValueError(f"{self.name}: {name} is not enabled")
        outer, repeat, patterns, body = self.enabled[name]
        self.scope = outer.copy()
        self.oracle = name
        self.failed_tests.clear()
        if repeat is None:
            del self.enabled[name]
        else:
            self.counts[repeat] += 1
            self.scope[repeat] = self.counts[repeat]
        for pattern, value in zip(patterns, inputs, strict=True):
            if not self._match(pattern, value):
                raise Blocked(self.name, name)
        before = len(self.events)
        result = self._eval(body)
        self.calls.append((name, [event[0] for event in self.events[before:]]))
        return result

    def value(self, name, *, indices=None):
        """Require a unique binding, or a specific replication instance."""
        if indices is not None:
            return self.variables[name, indices]
        value, = (v for (var, _), v in self.variables.items() if var == name)
        return value

    def _match(self, pattern, value):
        match pattern:
            case ["bind", var, indices]:
                key = var, tuple(self.scope[i] for i in indices)
                if key in self.variables:
                    raise ValueError(f"{self.name}: repeated variable {var}")
                self.variables[key] = value
                return True
            case ["equal", term]:
                expected = self._eval(term)
                if expected == value:
                    return True
                self.failed_tests.append(("equal", expected))
                return False
            case ["match", symbol, patterns]:
                return (isinstance(value, tuple) and value[0] == symbol
                        and all(self._match(p, x) for p, x in zip(patterns, value[1:], strict=True)))
            case _:
                raise ValueError("Unsupported CryptoVerif pattern")

    def _find(self, indices, defined, condition):
        # All indexed searches in these models range over one previously
        # defined array. Enumerate its actual entries in the current session.
        if not indices:
            return all(self._reference(ref) in self.variables for ref in defined) and boolean(self._eval(condition))
        (binding, index), = indices
        (ref,) = defined
        if ref[2][0] != ["index", index]:
            raise ValueError("Expected a search on the first array index")
        for var, key in self.variables:
            if var == ref[1]:
                self.scope[index] = key[0]
                if self._reference(ref) == (var, key) and boolean(self._eval(condition)):
                    return self._match(binding, key[0])
        return False

    def _reference(self, node):
        tag, var, args = node
        if tag != "var":
            raise ValueError("Expected an indexed variable")
        return var, tuple(map(self._eval, args))

    def _eval(self, node):
        match node:
            case ["yield"]:
                raise Blocked(self.name, self.oracle)
            case ["var", _, _]:
                return self.variables[self._reference(node)]
            case ["index", name]:
                return self.scope[name]
            case ["apply", "first_H", []]:
                return self.samples["first_H"]
            case ["apply", name, args]:
                return apply(name, list(map(self._eval, args)))
            case ["new", binding, kind, body]:
                if kind in ("secretK", "bool"):
                    value = self.samples[binding[1]]
                elif kind == "skeyseed":
                    value = self.samples[kind]
                else:
                    value = ("fresh", self.random_scope, kind, binding[1], tuple(self.scope.values()))
                self._match(binding, value)
                return self._eval(body)
            case ["insert", "trusted_hosts", [key], body]:
                self.trusted.append(self._eval(key))
                return self._eval(body)
            case ["if", condition, yes, no]:
                if boolean(self._eval(condition)):
                    return self._eval(yes)
                self.failed_tests.append(("guard", condition[:2]))
                return self._eval(no)
            case ["let", pattern, value, yes, no]:
                return self._eval(yes if self._match(pattern, self._eval(value)) else no)
            case ["find", indices, defined, condition, yes, no]:
                return self._eval(yes if self._find(indices, defined, condition) else no)
            case ["event", name, args, body]:
                self.events.append((name, *map(self._eval, args)))
                return self._eval(body)
            case ["return", outputs, continuation]:
                result = tuple(map(self._eval, outputs))
                self._enable(continuation, self.scope)
                return result
            case _:
                raise ValueError(f"Unsupported CryptoVerif instruction {node[0]}")
