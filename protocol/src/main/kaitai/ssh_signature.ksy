meta:
  id: ssh_signature
  endian: be
  imports:
  - ssh_mldsa_p384_signature_blob
  - byte_string
  - ssh_mldsa_signature_blob
  - ecdsa_signature_blob
  - ssh_dss_signature_blob
  - ssh_ed25519_signature_blob
  - ssh_ed448_signature_blob
  - ssh_rsa_signature_blob
  - sk_ed25519_signature_blob
  - sk_ecdsa_p256_signature_blob
  - webauthn_sk_signature_blob
doc-ref: RFC 4253 section 6.6
doc: >
  Generic SSH signature structure. The signature blob format is defined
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
- id: signature_blob
  type:
    switch-on: algorithm_name
    cases:
      '"ssh-rsa"': ssh_rsa_signature_blob
      '"rsa-sha2-256"': ssh_rsa_signature_blob
      '"rsa-sha2-512"': ssh_rsa_signature_blob
      '"ssh-dss"': ssh_dss_signature_blob
      '"ecdsa-sha2-nistp256"': ecdsa_signature_blob
      '"ecdsa-sha2-nistp384"': ecdsa_signature_blob
      '"ecdsa-sha2-nistp521"': ecdsa_signature_blob
      '"ssh-ed25519"': ssh_ed25519_signature_blob
      '"ssh-ed448"': ssh_ed448_signature_blob
      '"sk-ssh-ed25519@openssh.com"': sk_ed25519_signature_blob
      '"sk-ecdsa-sha2-nistp256@openssh.com"': sk_ecdsa_p256_signature_blob
      '"sk-ecdsa-sha2-nistp384@openssh.com"': sk_ecdsa_p256_signature_blob
      '"ssh-mldsa-44"': ssh_mldsa_signature_blob(2420)
      '"ssh-mldsa-65"': ssh_mldsa_signature_blob(3309)
      '"ssh-mldsa-87"': ssh_mldsa_signature_blob(4627)
      '"ssh-mldsa44-ed25519"': ssh_mldsa_signature_blob(2484)
      '"ssh-mldsa87-p384"': ssh_mldsa_p384_signature_blob
      '"webauthn-sk-ecdsa-sha2-nistp256@openssh.com"': webauthn_sk_signature_blob
      '"webauthn-sk-ecdsa-sha2-nistp384@openssh.com"': webauthn_sk_signature_blob
      '"webauthn-sk-ecdsa-sha2-nistp256-cert-v01@openssh.com"': webauthn_sk_signature_blob
      '"webauthn-sk-ecdsa-sha2-nistp384-cert-v01@openssh.com"': webauthn_sk_signature_blob
      _: byte_string
