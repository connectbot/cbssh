meta:
  id: openssh_mldsa_p384_private_key
  endian: be
  imports:
  - ssh_mldsa_p384_public_key_blob
  - p384_scalar
doc: OpenSSH ML-DSA-87/P-384 private key fields following the key type string.
doc-ref: https://datatracker.ietf.org/doc/html/draft-ietf-sshm-composite-sigs-01#section-4.1.4
seq:
- id: public_key
  type: ssh_mldsa_p384_public_key_blob
- id: len_private_key
  type: u4
  valid:
    min: 37
    max: 85
- id: private_key
  type: composite_private_key
  size: len_private_key
  valid:
    expr: len_private_key == _.seed.size + 4 + _.d.len_body
types:
  composite_private_key:
    seq:
    - id: seed
      size: 32
    - id: d
      type: p384_scalar
