"""Protocol correspondence controls, compiled only under build/cryptoverif."""
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True)
class Change:
    name: str
    profile: str
    divergence: str
    source: str
    original: str
    alternate: str


CHANGES = (
    Change("transcript", "X25519-GCM256", "initial.transcript", "crypto/KexAlgorithm.kt",
           "writeString(serverKexInit)", "writeString(if (@fault) clientKexInit else serverKexInit)"),
    Change("host-identity", "P256-GCM128", "initial.pin", "client/SshConnection.kt",
           "val publicKey = PublicKey(keyType, serverHostKey)",
           "val publicKey = PublicKey(keyType, if (@fault) byteArrayOf() else serverHostKey)"),
    Change("direction", "P384-GCM256", "initial.C", "crypto/KeyDerivation.kt",
           "deriveKey('C', keyLength)", "deriveKey(if (@fault) 'D' else 'C', keyLength)"),
    Change("expansion", "X25519-ChaCha", "initial.C2", "crypto/KeyDerivation.kt",
           "md.update(result, 0, offset)", "md.update(result, 0, offset)\n                if (@fault) md.update(keyId.code.toByte())"),
    Change("session-id", "P384-ChaCha", "rekey.sessionId", "client/SshConnection.kt",
           "if (sessionId == null) {", "if (sessionId == null || @fault) {"),
    Change("sequence-reset", "P256-GCM128", "initial.sequence", "client/SshConnection.kt",
           "packetIO.resetSendSequenceNumber()", "if (!@fault) packetIO.resetSendSequenceNumber()"),
    Change("gcm-counter", "X25519-GCM128", "initial.encrypt", "crypto/AesGcmCipher.kt",
           "putLong(invocationCounter)", "putLong(invocationCounter + if (@fault) 1L else 0L)"),
    Change("chacha-sequence", "P256-ChaCha", "initial.encrypt", "crypto/ChaCha20Poly1305Cipher.kt",
           "nonce[11] = seqNum.toByte()", "nonce[11] = (seqNum + if (@fault) 1L else 0L).toByte()"),
)


def sources():
    files = {}
    for change in CHANGES:
        path = Path("src/main/kotlin/org/connectbot/sshlib") / change.source
        original = files.get(path.name, path.read_text())
        if original.count(change.original) != 1:
            raise ValueError(f"Stale Kotlin control {change.name}")
        enabled = f'(System.getProperty("cbssh.crypto.fault") == "{change.name}")'
        files[path.name] = original.replace(change.original, change.alternate.replace("@fault", enabled))
    # Intercept the actual bytes at the four digest and cipher boundaries in the
    # separate test JVM. The normal jar and the main class directory are untouched.
    probe = "org.connectbot.sshlib.client.verification.CryptoVerifInputs"
    for source, anchor, template in (
        ("crypto/MlKemHybridKeyExchange.kt", "digest(combined)", 'digest(combined.also { @probe.record("combine", it) })'),
        ("crypto/MlKemNistHybridKeyExchange.kt", "digest(combined)", 'digest(combined.also { @probe.record("combine", it) })'),
        ("crypto/KexAlgorithm.kt", "md.digest(transcript.toByteArray())",
         'md.digest(transcript.toByteArray().also { @probe.record("hash", it) })'),
        ("client/SshConnection.kt", "entryC2S.create(c2sKey, c2sIv, true)",
         'entryC2S.create(c2sKey.also { @probe.record("C", it) }, c2sIv.also { @probe.record("A", it) }, true)'),
        ("client/SshConnection.kt", "entryS2C.create(s2cKey, s2cIv, false)",
         'entryS2C.create(s2cKey.also { @probe.record("D", it) }, s2cIv.also { @probe.record("B", it) }, false)'),
    ):
        path = Path("src/main/kotlin/org/connectbot/sshlib") / source
        original = files.get(path.name, path.read_text())
        if original.count(anchor) != 1:
            raise ValueError(f"Stale input capture in {source} at {anchor}")
        files[path.name] = original.replace(anchor, template.replace("@probe", probe))
    return files
