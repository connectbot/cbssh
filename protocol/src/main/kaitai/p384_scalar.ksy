meta:
  id: p384_scalar
  endian: be
doc: Positive SSH mpint with at most 48 magnitude bytes and only necessary sign padding.
doc-ref: RFC 4251 section 5
seq:
- id: len_body
  type: u4
  valid:
    min: 1
    max: 49
- id: body
  size: len_body
  valid:
    expr: (_[0] > 0 and _[0] < 128 and len_body <= 48) or (_[0] == 0 and len_body > 1 and _[1] >= 128)
