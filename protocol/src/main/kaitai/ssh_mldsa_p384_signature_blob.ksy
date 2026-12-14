meta:
  id: ssh_mldsa_p384_signature_blob
  endian: be
  imports:
  - p384_scalar
doc-ref: https://datatracker.ietf.org/doc/html/draft-ietf-sshm-composite-sigs-01
seq:
- id: len_signature
  type: u4
  valid:
    min: 4637
    max: 4733
- id: signature
  type: composite_signature
  size: len_signature
  valid:
    expr: len_signature == _.mldsa_signature.size + 4 + _.r.len_body + 4 + _.s.len_body
types:
  composite_signature:
    seq:
    - id: mldsa_signature
      size: 4627
    - id: r
      type: p384_scalar
    - id: s
      type: p384_scalar
