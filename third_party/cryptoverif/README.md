# CryptoVerif attribution and distribution notice

The cbssh test suite uses [CryptoVerif 2.13](https://bblanche.gitlabpages.inria.fr/cryptoverif/)
to verify cryptographic protocols in the computational model.
The [SSH model adaptation](../../sshlib/src/test/cryptoverif/rfc10042.patch)
and [traffic extension](../../sshlib/src/test/cryptoverif/traffic.patch)
are based on `examples/pq-ssh/ssh.m4.ocv` in the
[upstream distribution](https://cryptoverif.inria.fr/cryptoverif2.13.tar.gz).

Copyright (C) ENS, CNRS, INRIA, MPI-SP, 2005-2026

    Copyright ENS, CNRS, INRIA, MPI-SP
    contributors: Bruno Blanchet, Bruno.Blanchet@inria.fr
                  David Cadé
                  Aymeric Fromherz, Aymeric.Fromherz@inria.fr
                  Charlie Jacomme, Charlie.Jacomme@inria.fr
                  Benjamin Lipp, benjamin.lipp@mpi-sp.org

ConnectBot contributors adapted the SSH example on 2026-12-24 for the RFC
10042 transcript, pinned proposals, exchange-hash agreement and RFC 4253
session identifier. On the same date ConnectBot contributors extended the
adaptation with early server NEWKEYS, directional key installation and
authenticated application records, and added test controls on temporary
copies of the upstream SSH examples. The patches and resulting models
retain the upstream [CeCILL-B 1.0 license](LICENSE). The verifier and upstream examples are
downloaded only for verification and stay out of the published client.
The [test reader](../../sshlib/src/test/cryptoverif/read_game.ml) links
against the temporary verifier build to inspect its typed initial games.
The build discards the reader executable along with the verifier.

The license limits the licensors' liability and warranties. Articles 8 and
9 describe those limits and the risks associated with using this software.
Keep the original notices, these credits, and the license with any
redistribution. When distributing a modification, preserve the author and
date of each contribution and provide the credits required by article 5.3.4
in the documentation, user interface and public project description.
