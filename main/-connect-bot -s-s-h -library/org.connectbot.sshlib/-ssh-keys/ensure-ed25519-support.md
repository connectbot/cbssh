//[ConnectBot SSH Library](../../../index.md)/[org.connectbot.sshlib](../index.md)/[SshKeys](index.md)/[ensureEd25519Support](ensure-ed25519-support.md)

# ensureEd25519Support

[jvm]\
fun [ensureEd25519Support](ensure-ed25519-support.md)()

Enable software Ed25519 key generation and decoding for callers using JCA directly. If the installed providers cannot round-trip exportable keys, this registers sshlib's provider at highest priority for the process. SSH operations do not require this opt-in. Call once after installing other providers, off the UI thread.