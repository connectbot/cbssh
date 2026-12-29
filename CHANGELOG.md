# Changelog

## [Unreleased][Unreleased]

Changes for library users since `0.7.0`.

## [0.7.0][0.7.0]

Changes for library users since `0.6.18`.

### Added

- Added support for OpenSSH composite user and host certificates
  (`ssh-mldsa44-ed25519-cert` and `ssh-mldsa87-p384-cert`). Both require
  a provider for the corresponding signature algorithm. Host certificate
  negotiation remains opt-in.
- Added support for WebAuthn assertions from ES384 (P-384) security keys
  in `sshlib-webauthn`.

### Changed

- Updated the default algorithm order to match OpenSSH 10.7. Hybrid key
  exchanges still come first, followed by P-384 and P-521 ahead of
  Curve25519 and P-256. The client now prefers P-384 and P-521 for
  classical host keys and P-384 for security keys.

### Fixed

- Delayed automatic rekeying until login completes. This prevents OpenSSH
  from rejecting authentication when a large certificate triggers the
  rekey threshold. Servers can still initiate a rekey during login.

## [0.6.18][0.6.18]

Changes for library users since `0.6.17`.

### Added

- Added `ConnectResult.AlgorithmMismatch.legacyOffer()` to suggest the
  minimum exceptions to the default policy needed for a legacy server.

### Fixed

- Reassembled forwarded agent requests split across packets, fixing
  intermittent `agent refused operation` errors when using a forwarded key.
- Retried rejected RSA probes with the other advertised RSA SHA-2 algorithm
  when client policy permits it. This restores login on OpenSSH versions
  before 9.6 that advertise both algorithms but accept only one
  (connectbot/connectbot#2822).

## [0.6.17][0.6.17]

Changes for library users since `0.6.16`.

### Added

- Added support for OpenSSH ES384 security keys (`SkAlgorithm.ECDSA_P384`).

### Fixed

- Closed the connection when the SSH handshake times out and released
  callers waiting for pending requests during shutdown.
- Rejected overlapping authentication attempts and ignored duplicate or
  cancelled keyboard-interactive responses.
- Prevented delayed cleanup from closing a new channel that reused the
  same channel ID.
- Rejected SSH global and channel replies that arrive before the writer
  selects the request, including during key exchange.
- Preserved channel request replies across cancellation and shutdown so
  callers still receive the result when a command exits immediately.
- Rejected channel window adjustments and debits outside the available range.
- Matched SFTP replies to the expected response type and request ID.
  To prevent delayed replies from reaching a later caller, each session
  uses each ID only once. After 2^32 requests, including ID zero, further
  requests return `SftpResult.ProtocolError`. Open a new SFTP session to
  continue.

## [0.6.16][0.6.16]

Changes for library users since `0.6.15`.

### Fixed

- Restored password fallback when the server rejects keyboard-interactive
  authentication before sending a challenge and still offers password
  authentication (connectbot/connectbot#2793).
- Preserved the server's list of available authentication methods after
  a failed attempt and avoided duplicate prompts after a challenge.
- Fixed SOCKS5 forwarding to report success only after the SSH server
  opens the destination connection.
- Limited how long incomplete tunnels can hold resources and released
  forwarding channels and sockets on cancellation, disconnect or I/O
  failure.
- Closed sockets that connected after another address had already won
  the connection race.

## [0.6.15][0.6.15]

Changes for library users since `0.6.14`.

### Fixed

- Fixed a crash when exporting Ed25519 private keys in OpenSSH format on
  Android versions that lack `EdECPrivateKey` (connectbot/connectbot#2780).
- Fixed a race when opening an SSH session during shutdown. A pending open
  now reports a transport failure instead of throwing `IllegalStateException`
  (connectbot/connectbot#2781).

## [0.6.14][0.6.14]

Changes for library users since `0.6.13`.

### Added

- Added support for OpenSSH ML-DSA-87/P-384 composite keys.
- Added `ConnectionInfo.isServerHostKeyPostQuantum` to report whether the
  server uses a post-quantum host key independently of the key exchange.

### Fixed

- Restored software Ed25519 key generation and decoding through
  `SshKeys.ensureEd25519Support()` on Android devices whose providers
  require Android Keystore keys (connectbot/connectbot#2777).
- Fixed local and SOCKS5 forwarding so a failed channel open closes only
  the affected socket and leaves the listener available for new connections.

## [0.6.13][0.6.13]

Changes for library users since `0.6.12`.

### Fixed

- Fixed RSA public-key authentication with OpenSSH 7.2 through 9.5. These
  servers send `SSH_MSG_EXT_INFO` without advertising `ext-info-s` in
  their key exchange algorithm list. The client now accepts the packet
  and uses `server-sig-algs` to select an RSA signature algorithm (#471).

## [0.6.12][0.6.12]

Changes for library users since `0.6.11`.

### Fixed

- Fixed SOCKS5 forwarding to keep relaying replies after the client closes
  its write side (#465).
- Removed Kaitai schemas from runtime artifacts and kept them in the sources
  JAR. Removed the unused `protobuf-java` runtime dependency from Tink.

## [0.6.11][0.6.11]

Changes for library users since `0.6.10`.

### Added

- Added `SshClient.lastRekeyAtEpochMillis` to report when the most recent
  rekey completed, in milliseconds since the Unix epoch.

### Fixed

- Fixed concurrent writes stalling on session and forwarding channels when
  the server replenished the send window. Sending EOF now also wakes writers
  waiting for window space.
- Fixed SFTP operations that expect a status reply so they report success
  only when the server returns `SSH_FX_OK`.

## [0.6.10][0.6.10]

Changes for library users since `0.6.9`.

### Changed

- Reduced allocations during SSH packet processing by reusing buffers.

### Fixed

- Fixed agent forwarding so the server receives the forwarding request before
  the shell starts and can set `SSH_AUTH_SOCK` for the session.

## [0.6.9][0.6.9]

Changes for library users since `0.6.8`.

### Changed

- Updated vendored Bouncy Castle cryptographic implementations to 1.87.

### Fixed

- Replied to incoming channel requests that require responses, preventing
  OpenSSH keepalive probes from timing out and disconnecting active sessions
  (#415). Unsupported requests receive failure replies, while handled exit
  notifications receive success replies.
- Updated SNTRUP761 key exchange to bind rejection secrets to the received
  ciphertext when rejecting invalid ciphertexts.

## [0.6.8][0.6.8]

Changes for library users since `0.6.7`.

### Added

- Added public API `SshSigning.encodeEcdsaSignature()` to convert externally
  generated DER ECDSA signatures into SSH signature blobs.

### Fixed

- Tightened ECDSA signature encoding validation

## [0.6.7][0.6.7]

Changes for library users since `0.6.6`.

### Added

- Added OpenSSH WebAuthn signature packing and the optional `sshlib-webauthn`
  artifact for JSON request/response handling when integrating passkey
  authentication. See [WebAuthn integration](docs/SK_AUTH.md#webauthn--android-credential-manager).
- Added Security Key host-key verification for Ed25519 and ECDSA P-256,
  including WebAuthn signatures and Security Key host certificates.
- Added support for the `curve25519-sha256@libssh.org` key-exchange alias
  for compatibility with older SSH servers.

## [0.6.6][0.6.6]

Changes for library users since `0.6.5`.

### Fixed

- Reduced Diffie-Hellman group-exchange handshake delays on slower devices by
  removing expensive safe-prime tests of server-supplied groups while retaining
  structural parameter checks.

## [0.6.5][0.6.5]

Changes for library users since `0.6.4`.

### Fixed

- ECDSA host keys and NIST ECDH key exchange no longer fail with
  `NoSuchMethodError` on Android 12 and older: EC points are decoded without
  `BigInteger(int, byte[], int, int)`, which Android has only since API 33.
  The failure killed the app when the server sent its host keys after login.

## [0.6.4][0.6.4]

Changes for library users since `0.6.3`.

### Changed

- Expanded Diffie-Hellman group-exchange diagnostics with requested and received
  group sizes, and promoted group-validation and client-key-generation timing
  logs to INFO to help diagnose slow handshakes.

## [0.6.3][0.6.3]

Changes for library users since `0.6.2`.

### Added

- Added `SshClientConfig.handshakeTimeoutMs`, `sftpRequestTimeoutMs`,
  `hostKeyUpdateTimeoutMs`, and `disconnectTimeoutMs` to configure initial
  handshake, ordinary SFTP response, host-key update, and final disconnect-write
  deadlines. Defaults are 30 seconds for the first three and 5 seconds for
  disconnect writes; set any of them to `0` for an unlimited wait.
- Added debug timing logs for Diffie-Hellman group-exchange validation and
  client key generation to help diagnose slow handshakes.

## [0.6.2][0.6.2]

Changes for library users since `0.6.1`.

### Added

- Added OpenSSH user and host certificate support for Ed25519, RSA, and ECDSA,
  including certificate authentication overloads for async and blocking clients.
  Security Key user certificates are supported through application-provided signers.
- Added opt-in host certificate negotiation, CA trust through `KnownHostsVerifier`
  and `CertificateAuthorityVerifier`, and OpenSSH key revocation list support
  through `SshKeyRevocationList`. See [SSH certificates](docs/SSH_CERTIFICATES.md).
- Added `SshCryptoPolicy` with `DEFAULT`, `FUTURE`, `FIPS`, and `LEGACY` presets,
  custom algorithm expressions, and minimum RSA and Diffie-Hellman key sizes.
  The `FIPS` preset filters algorithms; it does not establish FIPS validation.
- Added an algorithm catalog with provider availability, independent public-key
  authentication algorithm selection, and structured policy warnings.

### Fixed

- Fixed a Poly1305 final-carry error that could cause intermittent
  `chacha20-poly1305@openssh.com` interoperability failures by using the
  Bouncy Castle implementation
  (thanks [@THEBMOREJOKER](https://github.com/THEBMOREJOKER)).

## [0.6.1][0.6.1]

Changes for library users since `0.6.0`.

### Fixed

- Fixed connections to older SSH servers that terminate identification banners
  with LF instead of CRLF, including legacy OpenSSH servers.
- Tightened identification-banner validation to reject malformed banners and
  enforce the 255-byte limit including the line ending.

## [0.6.0][0.6.0]

Changes for library users since `0.5.1`.

### Added

- Added ML-KEM-768/P-256 and ML-KEM-1024/P-384 hybrid key exchanges,
  plus SNTRUP761/X25519 key exchange under both standard and OpenSSH names.
- Added opt-in pure ML-KEM key exchanges: `mlkem768-sha256` and
  `mlkem1024-sha384`.
- Added platform-backed ML-DSA-44/65/87 and ML-DSA-44/Ed25519 signatures
  for host verification, public-key authentication, and agent session binding,
  plus ML-DSA-87/P-384 composite host keys. Composite host algorithms are
  enabled by default when supported by an installed provider; pure ML-DSA
  host algorithms remain opt-in.
- Added private-key import and export for supported post-quantum keys,
  including encrypted OpenSSH and PKCS#8 PEM formats.
- Added OpenSSH host-key rotation support with proof verification, including
  post-quantum signatures.
- Exposed the connected peer address through `SshClient.remoteAddress` and
  the transport API.
- Added optional `AgentProvider` operations for adding and removing identities,
  confirmation and lifetime constraints, and agent locking and unlocking.

### Changed

- Published Maven artifacts now include SLSA provenance.

### Fixed

- Fixed multi-factor authentication to follow updated server authentication
  methods after partial success, retry keys for subsequent factors, and avoid
  reusing a key that already completed a factor.

## [0.5.1][0.5.1]

Changes for library users since `0.5.0`.

### Added

- Added `SshClientConfig.keepAliveIntervalMs` for SSH ignore-message heartbeats
  (thanks [@JDis03](https://github.com/JDis03)).
- Added session environment-variable requests.
- Added the SFTP `copy-data` extension for server-side file copies
  (thanks [@JDis03](https://github.com/JDis03)).

### Fixed

- Preserved unread session and forwarding output through automatic connection teardown after
  remote channel close, including exec stderr and buffered SFTP responses (#317).
- Released retained delivery workers and buffers on explicit session close or client disconnect,
  including when the network has already shut down.
- Contained background transport and chaff-write failures during shutdown and
  discarded in-flight channel data after local close
  (thanks [@ptgamr](https://github.com/ptgamr)).
- Enforced RFC 10042 hybrid key-exchange validation.

## [0.5.0][0.5.0]

Changes for library users since `0.4.2`.

### Added

- Added support for reading OpenSSH private keys encrypted with
  `aes128-gcm@openssh.com` and `aes256-gcm@openssh.com`.
- Added `SshClientConfig.sessionWindowSize` and `SshClientConfig.sftpWindowSize`
  to configure receive windows for session channels and channels opened by
  `SshClient.openSftp` independently.

### Changed

- Increased default receive windows from 64 KiB to 2 MiB for session channels
  and 8 MiB for SFTP channels to improve throughput on higher-latency connections.
- Improved SSH and SFTP transfer performance by batching channel writes and
  receive-window updates, pipelining SFTP frames, and reducing buffer copies
  and allocations.
- Serialized protocol decisions independently of transport writes, keeping
  incoming packet processing and shutdown responsive under backpressure.

### Fixed

- Prevented valid packets arriving during suspended writes from causing
  spurious disconnects by serializing complete connection state transitions.
- Preserved reply ordering when requests are cancelled after being admitted
  for transmission.
- Released SFTP lifecycle locks before waiting for writes to prevent deadlocks
  under transport or channel-window backpressure.
- Cancelled pending remote forwarding handlers and released sockets and
  selector resources when forwarding ends or fails.
- Improved Android key compatibility by falling back to JVM Base64 operations
  when Android calls fail and accepting Ed25519 private keys with PKCS#8
  encodings regardless of their implementation class name.

## [0.4.2][0.4.2]

Changes for library users since `0.4.1`.

### Changed

- Deprecated `SshKeys.ensureEd25519Support()` because Ed25519 support is now
  selected automatically without modifying the global JCE provider list.

### Fixed

- Preserved unread session output, error output, extended data, and forwarded
  channel data when the remote peer closes a channel.
- Validated JCE providers with raw-key operations before selecting them for
  Ed25519, Ed448, ECDSA, RSA, and X25519, avoiding failures from providers such
  as AndroidKeyStore that advertise algorithms but reject non-keystore keys.

## [0.4.1][0.4.1]

Changes for library users since `0.4.0`.

### Changed

- Bound TLA+ Terrapin model to implementation and tightened up the SFTP model.

### Fixed

- Ensured channels are unregistered and old channels are closed in the registry.

## [0.4.0][0.4.0]

Changes for library users since `0.3.1`.

### Added

- Added `SshSession.exitInfo` (`Deferred<SessionExit>`) to expose remote execution
  exit status (`SessionExit.Status`) and exit signal (`SessionExit.Signal`) details
  sent via `SSH_MSG_CHANNEL_REQUEST` `exit-status` and `exit-signal` messages.
- Added formal TLA+ specifications and model checking for verifying state machine
  transitions, channel isolation, and Terrapin attack mitigation.

### Changed

- Converted channel lifecycle management to explicit state machines using `KStateMachine`
  to support formal modeling and strict state separation.
- Updated default algorithm preference lists to prioritize modern cryptographic
  ciphers, key exchanges, and MACs.

### Fixed

- Enforced strict session binding (session ID and host key verification) for forwarded
  SSH agent signing requests.
- Implemented receive-window backpressure across channel types (session, port
  forwarding, and agent) to prevent window overflows.
- Bounded nested field sizes and entry counts during SFTP response decoding to
  prevent excessive memory allocation from malformed responses.
- Verified host-key proof signatures prior to trusting host keys during key exchange.
- Validated parameter boundaries and key lengths during Diffie-Hellman group exchange.
- Directionally isolated rekeying state transitions to handle inbound and outbound
  key exchange independently.
- Decoupled SSH agent response handling from the main packet loop to prevent connection
  deadlocks.
- Hardened connection tear-down to ensure transport closure occurs cleanly and only
  once under concurrent close requests.
- Ensured `ssh-rsa` algorithm wishlist selections are honored when explicitly specified.
- Switched outbound SSH packet padding generation to cryptographically secure random values.
- Fixed passphrase encryption when exporting Ed25519 private keys to PKCS#8 format.

## [0.3.1][0.3.1]

Changes for library users since `0.3.0`.

### Fixed

- Restricted maximum length constraints on SSH agent messages and packet payload fields
  to prevent excessive memory allocation when processing untrusted wire data
  (GHSA-ch3q-cw5r-f4hg).
- Hardened DER length and integer parsing for ASN.1 private keys to prevent integer
  overflow and excessive memory allocation (GHSA-vc8p-8pxg-rfwg).

## [0.3.0][0.3.0]

Changes for library users since `0.2.1`.

### Added

- Added FIDO2 / Security Key authentication helpers for
  `sk-ssh-ed25519@openssh.com` and `sk-ecdsa-sha2-nistp256@openssh.com` keys
  in the new `org.connectbot.sshlib.sk` package. The library handles the SSH
  wire-format pieces while callers provide their own CTAP2 transport.
- Added `AuthHandler.onBanner(message)` so applications can display
  `SSH_MSG_USERAUTH_BANNER` messages during authentication.
- Added `KtorTcpTransport.getLocalAddress()` to expose the local socket address
  assigned to a connected TCP transport.
- Added `docs/ALGORITHMS.md` with the complete supported algorithm list and
  `docs/SK_AUTH.md` with Security Key authentication guidance.

### Changed

- `SshClient(...)` and `BlockingSshClient(...)` convenience constructors now
  require an explicit `HostKeyVerifier`. This makes host-key verification a
  required caller decision instead of allowing a convenience constructor that
  could not build a valid `SshClientConfig`.
- `AuthHandler.onSignatureRequest()` is documented as a verbatim signature
  extension point for local private keys, SSH agents, and FIDO2 authenticators.

### Fixed

- Authentication banners are now delivered to callers during every authentication
  step instead of only being logged.
- `SshSigning.sign()` now rejects `sk-*` algorithms with an actionable error,
  since Security Key private material lives on the authenticator and must be
  signed through `AuthHandler.onSignatureRequest()`.
- Hardened host-key signature verification by requiring the signature algorithm
  to match the negotiated host-key algorithm.
- Hardened agent session-binding signature verification by requiring the
  signature algorithm to be compatible with the key type.
- Hardened key exchange and channel handling by rejecting all-zero ECDH shared
  secrets, invalid DH group-exchange parameters, channel-window overflows, and
  incoming channel data that exceeds the local receive window.
- Limited zlib decompression output per packet to reduce decompression-bomb
  denial-of-service risk.

[Unreleased]: https://github.com/connectbot/cbssh/compare/v0.7.0...main
[0.7.0]: https://github.com/connectbot/cbssh/compare/v0.6.18...v0.7.0
[0.6.18]: https://github.com/connectbot/cbssh/compare/v0.6.17...v0.6.18
[0.6.17]: https://github.com/connectbot/cbssh/compare/v0.6.16...v0.6.17
[0.6.16]: https://github.com/connectbot/cbssh/compare/v0.6.15...v0.6.16
[0.6.15]: https://github.com/connectbot/cbssh/compare/v0.6.14...v0.6.15
[0.6.14]: https://github.com/connectbot/cbssh/compare/v0.6.13...v0.6.14
[0.6.13]: https://github.com/connectbot/cbssh/compare/v0.6.12...v0.6.13
[0.6.12]: https://github.com/connectbot/cbssh/compare/v0.6.11...v0.6.12
[0.6.11]: https://github.com/connectbot/cbssh/compare/v0.6.10...v0.6.11
[0.6.10]: https://github.com/connectbot/cbssh/compare/v0.6.9...v0.6.10
[0.6.9]: https://github.com/connectbot/cbssh/compare/v0.6.8...v0.6.9
[0.6.8]: https://github.com/connectbot/cbssh/compare/v0.6.7...v0.6.8
[0.6.7]: https://github.com/connectbot/cbssh/compare/v0.6.6...v0.6.7
[0.6.6]: https://github.com/connectbot/cbssh/compare/v0.6.5...v0.6.6
[0.6.5]: https://github.com/connectbot/cbssh/compare/v0.6.4...v0.6.5
[0.6.4]: https://github.com/connectbot/cbssh/compare/v0.6.3...v0.6.4
[0.6.3]: https://github.com/connectbot/cbssh/compare/v0.6.2...v0.6.3
[0.6.2]: https://github.com/connectbot/cbssh/compare/v0.6.1...v0.6.2
[0.6.1]: https://github.com/connectbot/cbssh/compare/v0.6.0...v0.6.1
[0.6.0]: https://github.com/connectbot/cbssh/compare/v0.5.1...v0.6.0
[0.5.1]: https://github.com/connectbot/cbssh/compare/v0.5.0...v0.5.1
[0.5.0]: https://github.com/connectbot/cbssh/compare/v0.4.2...v0.5.0
[0.4.2]: https://github.com/connectbot/cbssh/compare/v0.4.1...v0.4.2
[0.4.1]: https://github.com/connectbot/cbssh/compare/v0.4.0...v0.4.1
[0.4.0]: https://github.com/connectbot/cbssh/compare/v0.3.1...v0.4.0
[0.3.1]: https://github.com/connectbot/cbssh/compare/v0.3.0...v0.3.1
[0.3.0]: https://github.com/connectbot/cbssh/compare/v0.2.1...v0.3.0
