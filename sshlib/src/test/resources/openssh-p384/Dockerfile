FROM alpine:edge@sha256:2dea97a48e36f00d50cb2bb9dda99384da355affd1e2041e85dcf20321d9cc83
ARG OPENSSH_REVISION
RUN apk add --no-cache build-base openssl-dev zlib-dev linux-headers curl
RUN curl -fsSL "https://cdn.openbsd.org/pub/OpenBSD/OpenSSH/portable/openssh-${OPENSSH_REVISION}.tar.gz" -o /tmp/src.tar.gz && \
    echo "16f91007ae0b9730bafaa2d5f2ecf085e03e815d2c4283c325b4bfbb20d12460  /tmp/src.tar.gz" | sha256sum -c - && \
    mkdir /tmp/src && cd /tmp/src && tar -xzf ../src.tar.gz --strip-components=1 && \
    ./configure --prefix=/usr --sysconfdir=/etc/ssh --with-privsep-path=/var/empty && \
    make -j4 && make install-nokeys && \
    ssh -Q key | grep -Fx ssh-mldsa87-p384
RUN adduser -D testuser && echo 'testuser:unused' | chpasswd && \
    mkdir -p /var/empty /home/testuser/.ssh && chown testuser /home/testuser/.ssh
CMD ["sh", "-ec", "ssh-keygen -q -t mldsa87-p384 -N '' -f /etc/ssh/host && exec /usr/sbin/sshd -D -e -h /etc/ssh/host -o HostKeyAlgorithms=ssh-mldsa87-p384 -o PubkeyAcceptedAlgorithms=ssh-mldsa87-p384,ssh-mldsa44-ed25519-cert,ssh-mldsa87-p384-cert,sk-ecdsa-sha2-nistp384@openssh.com -o AuthenticationMethods=publickey"]
