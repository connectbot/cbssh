"""Reviewed families of JVM inputs. Numbers are signed, object IDs are identities."""

from itertools import product

from mutations import controls, table

IMAX = 2147483647
UMAX = 4294967295
BIT = (0, 1)
MASKS = tuple(product(BIT, repeat=2))
FOUR = tuple(product(BIT, repeat=4))
MIN = -(2**63)
MAX = 2**63 - 1


def cases(name):
    if name in ("consumeLocal", "consumeRemote"):
        return product((0, 4, 5, IMAX if name == "consumeLocal" else UMAX), (-1, 0, 3, 4, 5, IMAX))
    if name == "releaseLocal":
        return (
            (limit, threshold, now, held, amount)
            for limit, threshold, now, held in [
                (12, 4, 2, 2),
                (8, 8, 0, 7),
                (IMAX, IMAX, 0, 0),
                (IMAX, 1, IMAX, 0),
            ]
            for amount in (-1, 0, 1, 2, 3, 8, 9, IMAX)
        )
    if name == "adjustRemote":
        return product((0, 1, IMAX, UMAX - 1, UMAX), (MIN, -1, 0, 1, UMAX - 1, UMAX, UMAX + 1, MAX))
    if name == "sendChunkSize":
        return product((0, 9, IMAX + 1, UMAX), (0, 8, IMAX), (0, 4, IMAX))
    if name == "boundRemotePacketSize":
        return [(x,) for x in (MIN, -1, 0, 1, 32767, 32768, 32769, IMAX, UMAX, UMAX + 1, MAX)]
    if name in ("exhausted", "allocate", "getId"):
        return [(i,) for i in (0, 1, IMAX, IMAX + 1, UMAX, UMAX + 1, MAX)]
    if name == "accepts":
        return product(range(3), repeat=2)
    if name == "getHasCapacity":
        return [(n,) for n in (0, 1, 127, 128, 129)]
    if name == "getHasReply":
        return [(n,) for n in (0, 1, 2, 128)]
    if name == "writing":
        return product(range(4), range(1, 5))
    if name == "receiveReply":
        return ((s, a) for s in (0, 1, 2, 128) for a in (0, 1, 2, 128) if a <= s)
    if name == "settle":
        return ((s, a, p) for s in (1, 2, 3) for a in range(1, s + 1) for p in BIT)
    if name.startswith("aead_"):
        return MASKS
    if name.startswith("pair_") and name != "pair_destroy" or name.startswith("install"):
        return product(BIT, repeat=3)
    if name == "pair_destroy" or name.startswith("enable"):
        return FOUR
    if name.startswith("reset"):
        return [(x,) for x in (0, 1, IMAX, UMAX)]
    if name in ("eligible", "canStartBatch"):
        return product((0, 1, 2, IMAX), (-1, 0, 1, 4, 5, 6, 7, 20, 21, 49, 50, 93, 94, 95, 255))
    if name == "canAppendBatch":
        return (
            (n, t, a, b)
            for n in (1, 7, 8)
            for t in (94, 95)
            for a, b in ((0, 0), (1, 2), (262143, 1), (262143, 2), (IMAX, 1), (1, IMAX))
        )
    if name in ("beginKex", "releaseGate"):
        return [(n,) for n in (0, 1, 2, IMAX - 1, IMAX)]
    if name == "selectable":
        return product((-1, 0, 1), BIT)
    if name == "checkCaller":
        return [(-1,), (0,), (1,)]
    if name in ("insertLocked", "bindLocked"):
        return product(BIT, (0, 1, 2), BIT, BIT)
    if name == "promoteLocked":
        return product(BIT, (0, 1, 2), BIT, BIT, BIT, BIT)
    if name == "ownsChannel":
        return [(0,), (1,)]
    if name == "removeLocked":
        return product((0, 1, 2), BIT, (0, 1, 2))
    if name == "detachLocked":
        return [(-1,), (0,), (1,), (2,)]
    raise ValueError(name)


def inputs(slices):
    rows = [
        name + " " + " ".join(map(str, args))
        for group, name, *_ in table("methods", 5)
        if group in slices
        for args in cases(name)
    ]
    _, required = controls(slices)
    if not rows or len(rows) != len(set(rows)) or set(required.values()) - set(rows):
        raise ValueError("Missing or duplicated differential case")
    return rows
