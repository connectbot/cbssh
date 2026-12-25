"""Protocol correspondence controls, compiled only under build/cryptoverif."""
from dataclasses import dataclass
from pathlib import Path

from replay import EPOCHS


@dataclass(frozen=True)
class Site:
    name: str
    observation: str
    source: str
    original: str
    alternate: str
    cipher: str = ""


def sites():
    yield Site("transcript", "transcript", "crypto/KexAlgorithm.kt",
               "writeString(serverKexInit)", "writeString(if (@fault) clientKexInit else serverKexInit)")
    connection = "client/SshConnection.kt"
    yield Site("host-identity", "pin", connection, "val publicKey = PublicKey(keyType, serverHostKey)",
               "val publicKey = PublicKey(keyType, if (@fault) byteArrayOf() else serverHostKey)")
    yield Site("session-id", "sessionId", connection,
               "if (sessionId == null) {", "if (sessionId == null || @fault) {")
    yield Site("previous-session-id", "sessionId", connection, "serverHostKeyBlob = serverHostKey",
               "serverHostKeyBlob = serverHostKey\n                        if (@fault) sessionId = "
               "org.connectbot.sshlib.client.verification.CryptoVerifInputs.previousHash()")
    derivation = "crypto/KeyDerivation.kt"
    for label, other in zip("ABCDEF", "BADCFE"):
        yield Site(f"label-{label}", label, derivation, f"deriveKey('{label}',",
                   f"deriveKey(if (@fault) '{other}' else '{label}',")
    for label in "CD":
        update = "md.update(result, 0, offset)"
        yield Site(f"expand-{label}", label + "2", derivation, update,
                   f"{update}\n                if (@fault && keyId == '{label}') md.update(keyId.code.toByte())")
    for direction, operation in (("send", "encrypt"), ("receive", "decrypt")):
        reset = f"packetIO.reset{direction.title()}SequenceNumber()"
        yield Site(f"reset-{direction}", direction + "Sequence", connection, reset, "if (!@fault) " + reset)
        spec = ("val gcmSpec = GCMParameterSpec(128, buildNonce())\n"
                f"        cipher.init(Cipher.{operation.upper()}_MODE,")
        yield Site(f"record-gcm-{direction}", operation, "crypto/AesGcmCipher.kt", spec,
                   "if (@fault) invocationCounter++\n        " + spec, "aes")
        nonce = (f"fun {operation}Length(sequenceNumber: Long, "
                 + ("plainLength" if direction == "send" else "encryptedLength")
                 + ": ByteArray): ByteArray {\n        updateNonce(sequenceNumber)")
        yield Site(f"record-chacha-{direction}", operation, "crypto/ChaCha20Poly1305Cipher.kt", nonce,
                   nonce.replace("updateNonce(sequenceNumber)", "updateNonce(sequenceNumber + if (@fault) 1L else 0L)"),
                   "chacha")


@dataclass(frozen=True)
class Mutation:
    profile: str
    fault: str
    divergence: str

    @property
    def name(self):
        return f"{self.profile}/{self.fault}"


def mutations(suites):
    for profile, params in suites.items():
        for epoch in EPOCHS:
            for site in sites():
                if site.name == "session-id" and epoch == "initial":
                    continue
                if site.name == "previous-session-id" and epoch != "rekey2":
                    continue
                if params[4].startswith(site.cipher):
                    yield Mutation(profile, f"{epoch}.{site.name}", f"{epoch}.{site.observation}")


def sources():
    files = {}
    for change in sites():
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
