# syntax=docker/dockerfile:1
# --- Rust builder stage ---
FROM rust:1.92-slim AS rust-builder

WORKDIR /build

ARG REPO=https://github.com/GenSpectrum/LAPIS-SILO.git
ARG COMMIT=8d38b2739524cca52857d9d09ff05e9373cea4df

# Install the binary into /usr/local/cargo/bin
RUN cargo install --git $REPO --rev $COMMIT

# --- RhyDB build stage (with the LAPIS shim) ---
FROM ghcr.io/rhyorg/rhydb-dependencies@sha256:33d5ebf9b28b5ce36b4d1aebfeca2645c31cb95879762d51a41616d080ad5cc2 AS rhydb-builder

WORKDIR /src
# Resolved to the branch head on every build, so a new commit on the branch busts the cache
ADD https://github.com/corneliusroemer-agent/RhyDB.git#lapis-shim /rhydb
RUN cd /rhydb \
    && cp -r CMakeLists.txt CMakePresets.json Makefile conanfile.py buildScripts src app performance testBaseData /src/ \
    && cd /src && touch dependencies \
    && CMAKE_BUILD_PARALLEL_LEVEL=$(nproc) make build/Release/rhydb \
    && cp build/Release/rhydb /tmp/silo

# --- Python runtime stage ---
FROM python:3.11.18-slim

ENV PYTHONUNBUFFERED=1
WORKDIR /app

COPY pyproject.toml README.md /app/
COPY src /app/src

RUN pip install --no-cache-dir --upgrade pip \
    && apt-get update \
    && apt-get install -y --no-install-recommends zstd \
    && rm -rf /var/lib/apt/lists/* \
    && pip install --no-cache-dir .

# Copy the compiled Rust binary into PATH
COPY --from=rust-builder /usr/local/cargo/bin/legacy-ndjson-transformer /usr/local/bin/legacy-ndjson-transformer

# Copy the SILO binary
COPY --from=rhydb-builder /tmp/silo /usr/local/bin/silo

ENTRYPOINT ["silo-import"]
