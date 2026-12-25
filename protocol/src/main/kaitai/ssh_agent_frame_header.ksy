meta:
  id: ssh_agent_frame_header
  title: SSH Agent Protocol Frame Header
  endian: be
doc: |
  Length prefix of an SSH agent protocol message (IETF draft-ietf-sshm-ssh-agent).
  The message arrives over a byte stream, so the length has to be known before the
  message itself can be read. The upper limit is the one OpenSSH uses (AGENT_MAX_LEN).
seq:
  - id: length
    type: u4
    valid:
      min: 1
      max: 262144
    doc: Length of message_type + payload
