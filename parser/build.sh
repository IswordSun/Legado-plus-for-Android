#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Native executables are installed read-only by PackageManager. Never execute a downloaded book.
set -euo pipefail
cd "$(dirname "$0")"
root="${KINDLE_ROOT:-$PWD/shared}"
export KINDLE_ROOT="$(cd "$root" && pwd)"
base="${PLUS_PARSER_BUILD:-$PWD/../.build/parser}"
mkdir -p "$base"
base="$(cd "$base" && pwd)"
export CARGO_TARGET_DIR="$base/target"
if [[ "$KINDLE_ROOT" == "$PWD/shared" ]]; then
  export LEGADO_BUILD_DIR="${LEGADO_BUILD_DIR:-$base}"
fi
abi="${1:-arm64-v8a}"
case "$abi" in
  arm64-v8a) target=aarch64-unknown-linux-musl; cc=aarch64-linux-musl;;
  x86_64) target=x86_64-unknown-linux-musl; cc=x86_64-linux-musl;;
  armeabi-v7a) target=armv7-unknown-linux-musleabi; cc=arm-linux-musleabi;;
  *) echo "Unsupported Android ABI $abi" >&2; exit 2;;
esac
out="$base/$abi"
dest="$base/jniLibs/$abi"
mkdir -p "$out" "$dest"
# rquickjs-sys compiles QuickJS for the device, not the host. Cross-target
# tools must not leak into the host-side proc macros and build scripts.
export PLUS_ZIG_TARGET="$cc"
export "CC_${target//-/_}=$PWD/zig-cc.sh"
export "AR_${target//-/_}=zig ar"
if [[ "$abi" == armeabi-v7a ]]; then
  zig_lib=$(zig env | sed -n 's/^    \.lib_dir = "\(.*\)",$/\1/p')
  test -d "$zig_lib/libc/include/arm-linux-musl"
  for inc in include libc/include/{arm-linux-musl,generic-musl,arm-linux-any,any-linux-any}; do
    BINDGEN_EXTRA_CLANG_ARGS+=" -isystem \"$zig_lib/$inc\""
  done
  export BINDGEN_EXTRA_CLANG_ARGS
fi
export PLUS_NATIVE="$out"
archive="$KINDLE_ROOT/.build/libmobi-0.12.tar.gz"
sha=9a6fb2c56b916f8fa8b15e0c71008d908109508c944ea1d297881d4e277bf7e7
if [[ ! -f "$archive" ]]; then
  archive="$base/libmobi-0.12.tar.gz"
  if [[ ! -f "$archive" ]]; then
    curl --fail -L --retry 2 -o "$archive.part" https://github.com/bfabiszewski/libmobi/releases/download/v0.12/libmobi-0.12.tar.gz
    printf '%s  %s\n' "$sha" "$archive.part" | shasum -a 256 -c
    mv "$archive.part" "$archive"
  fi
fi
printf '%s  %s\n' "$sha" "$archive" | shasum -a 256 -c
src="$KINDLE_ROOT/engine"
native="$KINDLE_ROOT/native"
converter="$dest/libplusmobi.so"
if [[ ! -s "$converter" || "$src/libmobi-reflow.patch" -nt "$converter" || "$src/mobi_stream.h" -nt "$converter" || build.sh -nt "$converter" ]]; then
  dir="$(mktemp -d "$out/mobi.XXXXXX")"
  trap 'rm -rf "$dir"' EXIT
  tar xzf "$archive" --strip-components 1 -C "$dir" libmobi-0.12/src libmobi-0.12/tools
  patch -f -s --fuzz=0 -p1 -d "$dir" < "$src/libmobi-reflow.patch"
  cp "$src/mobi_stream.h" "$dir/tools"
  zig cc -target "$cc" -static -Os -s -Wl,-z,max-page-size=16384 -std=gnu99 -fno-builtin-memcmp \
    -DUSE_XMLWRITER -DUSE_MINIZ -ffunction-sections -fdata-sections -I "$dir/src" \
    "$dir/tools/"{mobitool,common}.c \
    "$dir/src/"{buffer,compression,debug,index,memory,meta,parse_rawml,read,structure,util,write,opf,xmlwriter,miniz}.c \
    -o "$dir/helper"
  mv "$dir/helper" "$converter"
fi
bash build-native.sh "$cc" "$out" "$KINDLE_ROOT"
(
  # Generated modules use absolute paths. Apply the shared registry mapping too,
  # and put the mappings in Cargo's fingerprint to invalidate older artifacts.
  wrapper="$KINDLE_ROOT/scripts/remap-worker-rustc.sh"
  if [[ "${RUSTC_WRAPPER:-}" != "$wrapper" ]]; then
    export KL_WORKER_RUSTC_WRAPPER="${RUSTC_WRAPPER-${CARGO_BUILD_RUSTC_WRAPPER:-}}"
    export RUSTC_WRAPPER="$wrapper"
  fi
  export KL_WORKER_SOURCE_DIR="$(cd "$KINDLE_ROOT" && pwd -P)"
  export KL_WORKER_TARGET_DIR="$(cd "$base" && pwd -P)/target"
  flags=(-C linker=rust-lld -C relocation-model=pic -C target-feature=+crt-static
         -C link-arg=-z -C link-arg=max-page-size=16384
         "--remap-path-prefix=$(pwd -P)=/legado-plus/parser"
         "--remap-path-prefix=$KL_WORKER_SOURCE_DIR=/kindle-legado/source"
         "--remap-path-prefix=$KL_WORKER_TARGET_DIR=/cargo/target")
  export CARGO_ENCODED_RUSTFLAGS="$(IFS=$'\x1f'; printf '%s' "${flags[*]}")"
  cargo build --locked --release --target "$target"
)
cp "$base/target/$target/release/plus-reader" "$dest/libplusreader.so"
pages="$dest/libpluspages.so"
for input in "$KINDLE_ROOT/scripts/build-pages.sh" "$src"/mupdf-*.patch "$native"/{page_decoder.c,fixed_epub_page.*,fixed_page_limits.h} build.sh \
    "$src/epub_reference.rs" "$src/vector"/Cargo.{toml,lock} "$src/vector/src/"*.rs; do
  if [[ ! -s "$pages" || "$input" -nt "$pages" ]]; then
    binary="$(bash "$KINDLE_ROOT/scripts/build-pages.sh" "android-$abi" | tail -1)"
    cp "$binary" "$out/pages.tmp"
    mv "$out/pages.tmp" "$pages"
    break
  fi
done
