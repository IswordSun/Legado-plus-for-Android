#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# cc-rs passes Rust target triples. Zig uses the same musl ABI with its own spelling.
set -eu
args=()
for arg in "$@"; do
  case "$arg" in
    --target=armv7-unknown-linux-musleabi|--target=aarch64-unknown-linux-musl|--target=x86_64-unknown-linux-musl) ;;
    *) args+=("$arg");;
  esac
done
exec zig cc -target "$PLUS_ZIG_TARGET" "${args[@]}"
