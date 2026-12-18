# --- Rust builder stage ---
FROM rust:1.92-slim AS rust-builder

WORKDIR /build

ARG REPO=https://github.com/GenSpectrum/LAPIS-SILO.git
ARG COMMIT=8d38b2739524cca52857d9d09ff05e9373cea4df

# Install the binary into /usr/local/cargo/bin
RUN cargo install --git $REPO --rev $COMMIT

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
# RhyDB with the LAPIS shim, built in https://github.com/corneliusroemer-agent/RhyDB/tree/lapis-perf
COPY --from=ghcr.io/corneliusroemer-agent/rhydb-lapis-shim:3506d4a1fae49a7ac4661ec9e9b711bc7fc51539 /usr/local/bin/rhydb /usr/local/bin/silo

ENTRYPOINT ["silo-import"]
