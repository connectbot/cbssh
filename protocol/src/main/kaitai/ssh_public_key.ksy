meta:
  id: ssh_public_key
  endian: be
  imports:
  - ssh_mldsa_p384_public_key_blob
  - byte_string
  - ssh_mldsa_public_key_blob
  - ecdsa_public_key_blob
  - ssh_dss_public_key_blob
  - ssh_ed25519_public_key_blob
  - ssh_ed448_public_key_blob
  - ssh_rsa_public_key_blob
  - sk_ed25519_public_key_blob
  - sk_ecdsa_p256_public_key_blob
  - sk_ecdsa_p384_public_key_blob
doc-ref: RFC 4253 section 6.6
doc: >
  Generic SSH public key structure. The key blob format is defined
  by the public key algorithm.
seq:
- id: len_algorithm_name
  type: u4
  valid:
    expr: _ <= _io.size - _io.pos
- id: algorithm_name
  type: str
  size: len_algorithm_name
  encoding: ASCII
- id: key_blob
  type:
    switch-on: algorithm_name
    cases:
      '"ssh-rsa"': ssh_rsa_public_key_blob
      '"ssh-dss"': ssh_dss_public_key_blob
      '"ecdsa-sha2-nistp256"': ecdsa_public_key_blob
      '"ecdsa-sha2-nistp384"': ecdsa_public_key_blob
      '"ecdsa-sha2-nistp521"': ecdsa_public_key_blob
      '"ssh-ed25519"': ssh_ed25519_public_key_blob
      '"ssh-ed448"': ssh_ed448_public_key_blob
      '"sk-ssh-ed25519@openssh.com"': sk_ed25519_public_key_blob
      '"sk-ecdsa-sha2-nistp256@openssh.com"': sk_ecdsa_p256_public_key_blob
      '"sk-ecdsa-sha2-nistp384@openssh.com"': sk_ecdsa_p384_public_key_blob
      '"ssh-mldsa-44"': ssh_mldsa_public_key_blob(1312)
      '"ssh-mldsa-65"': ssh_mldsa_public_key_blob(1952)
      '"ssh-mldsa-87"': ssh_mldsa_public_key_blob(2592)
      '"ssh-mldsa44-ed25519"': ssh_mldsa_public_key_blob(1344)
      '"ssh-mldsa87-p384"': ssh_mldsa_p384_public_key_blob
      _: byte_string
