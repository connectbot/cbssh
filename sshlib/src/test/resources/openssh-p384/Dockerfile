# Development snapshot until a portable release ships ssh-mldsa87-p384.
FROM alpine:edge@sha256:2dea97a48e36f00d50cb2bb9dda99384da355affd1e2041e85dcf20321d9cc83
ARG OPENSSH_REVISION
RUN apk add --no-cache autoconf automake build-base openssl-dev zlib-dev linux-headers curl
RUN curl -fsSL "https://codeload.github.com/openssh/openssh-portable/tar.gz/${OPENSSH_REVISION}" -o /tmp/src.tar.gz && \
    echo "cf3beb5dd73c96c43c7e9855a84d0af76246fd12ad1d37003e9a10a80b87470e  /tmp/src.tar.gz" | sha256sum -c - && \
    mkdir /tmp/src && cd /tmp/src && tar -xzf ../src.tar.gz --strip-components=1 && \
    autoreconf && ./configure --prefix=/usr --sysconfdir=/etc/ssh --with-privsep-path=/var/empty && \
    make -j4 && make install-nokeys && \
    ssh -Q key | grep -Fx ssh-mldsa87-p384
RUN adduser -D testuser && echo 'testuser:unused' | chpasswd && \
    mkdir -p /var/empty /home/testuser/.ssh && chown testuser /home/testuser/.ssh
CMD ["sh", "-ec", "ssh-keygen -q -t mldsa87-p384 -N '' -f /etc/ssh/host && exec /usr/sbin/sshd -D -e -h /etc/ssh/host -o HostKeyAlgorithms=ssh-mldsa87-p384 -o PubkeyAcceptedAlgorithms=ssh-mldsa87-p384,sk-ecdsa-sha2-nistp384@openssh.com -o AuthenticationMethods=publickey"]
