meta:
  id: sk_ecdsa_p384_public_key_blob
  endian: be
  imports:
    - byte_string
doc: >
  OpenSSH Security Key ECDSA P-384 public key blob.
  Defined in OpenSSH PROTOCOL.u2f section 3.1.
seq:
  - id: len_curve_name
    type: u4
    valid: 8
  - id: curve_name
    contents: "nistp384"
  - id: public_key
    type: byte_string
    doc: Uncompressed SEC1 point (0x04 || X || Y)
  - id: application
    type: byte_string
    doc: Relying-party identifier (e.g. "ssh:")
