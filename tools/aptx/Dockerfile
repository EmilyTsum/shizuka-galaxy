# Toolchain for native/aptx. The aptX payloads are linked at fixed addresses
# inside the stock libraries and their bytes are part of what was tested on
# the device, so the compiler is pinned: Ubuntu 24.04's clang/lld 18.1.3
# (release pocket, never changes) with the NDK 26.1 sysroot mounted at
# /ndk-sysroot by tools/build-aptx.sh.
# SPDX-License-Identifier: GPL-3.0-or-later
FROM ubuntu:24.04
RUN set -eu; export DEBIAN_FRONTEND=noninteractive; \
    apt-get update; \
    apt-get install -y --no-install-recommends \
      clang-18=1:18.1.3-1ubuntu1 lld-18=1:18.1.3-1ubuntu1 llvm-18=1:18.1.3-1ubuntu1 \
      python3 python3-venv ca-certificates; \
    rm -rf /var/lib/apt/lists/*; \
    python3 -m venv /opt/venv; \
    /opt/venv/bin/pip install --no-cache-dir pyelftools==0.33
RUN set -eu; mkdir -p /opt/ndk-bin; \
    for t in clang clang++; do \
      printf '#!/bin/sh\nexec /usr/bin/%s-18 --target=aarch64-linux-android34 --sysroot=/ndk-sysroot -fuse-ld=lld "$@"\n' "$t" >/opt/ndk-bin/$t; \
    done; \
    chmod +x /opt/ndk-bin/*
ENV PATH=/opt/ndk-bin:/opt/venv/bin:/usr/lib/llvm-18/bin:$PATH
