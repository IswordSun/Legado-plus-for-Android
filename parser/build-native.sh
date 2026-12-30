#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Build the same bounded parser as the Kindle reader, without its display,
# network worker or font renderer. No target binary is run.
set -euo pipefail
if [[ $# != 3 ]]; then echo "Usage: $0 host|TRIPLE OUTDIR KINDLE_ROOT" >&2; exit 2; fi
here="$(cd "$(dirname "$0")" && pwd)"
target=$1
mkdir -p "$2"
out="$(cd "$2" && pwd)"
src="$(cd "$3/native" && pwd)"
tmp="$(mktemp -d "$out/project.XXXXXX")"
trap 'rm -rf "$tmp"' EXIT
# Pull the upstream file-local decoding and chapter-opening routines as a unit.
# Fail at build time if upstream moves a boundary, rather than falling back to
# a second HTML, footnote or CSS implementation.
python3 - "$src" "$tmp/reader.inc" <<'PY'
from pathlib import Path
import sys
src = Path(sys.argv[1])
def part(name, start, stop):
    text = (src / name).read_text(encoding="utf-8")
    a = text.index(start)
    b = text.index(stop, a + len(start))
    return f'\n#line {text.count(chr(10), 0, a) + 1} "{name}"\n' + text[a:b]
pieces = [
    part("core/reader/layout.c", "int kl_core_utf8_next(", "static int no_start("),
    part("core/reader/reader.c", "uint64_t kl_core_reader_text_hash(", "int kl_core_reader_prepare("),
    part("core/reader/reader.c", "const kl_core_heading_style kl_core_chapter_opening_style=", "typedef struct {"),
    part("book.c", "static int base64_digit(", "char *kl_book_take_content("),
    part("book.c", "enum { FOOTNOTE_LIMIT =", "static int note_span("),
    part("book.c", "static int append_reference(", "static int parse_reference("),
    part("book.c", "static int compare_note_markers(", "int kl_book_notes_project("),
    part("book.c", "typedef struct {\n    footnote_parse parse;", "size_t kl_book_find_chapter("),
    part("epub.c", "typedef struct {\n    kl_epub *epub;\n    size_t capacity;", "#ifdef KL_DEVICE"),
    part("epub.c", "static int east_asian_prose(", "typedef struct {"),
    part("epub.c", "static int chapter_number_label(", "    if (scanning) {"),
    part("epub.c", "    if (mark_soft_wraps(epub,", "    if (doc->resource_count) {"),
    # Android resolves the worker's image table itself. Do not decode or
    # fopen any file referenced in a document here.
    "    (void)scanning;\n    return 0;\n}\n",
]
Path(sys.argv[2]).write_text("".join(pieces), encoding="utf-8")
# Keep the shared CSS cascade, including the reader's body-font override.
# Only resolve a face when that cascade asks for a local family by name.
doc = (src / "core/chapter/document.c").read_text(encoding="utf-8")
hook = "static int css_font_family(const char *name){"
if doc.count(hook) != 1:
    raise ValueError("CSS family resolver has changed")
Path(sys.argv[2]).with_name("document.c").write_text(doc.replace(hook, hook + """
    extern int kl_android_font_family(const char *);
    int embedded = kl_android_font_family(name);
    if (embedded >= 0) return embedded;
"""), encoding="utf-8")
PY
flags=(-std=gnu11 -O2 -fPIC -fvisibility=hidden -ffunction-sections -fdata-sections -I"$src" -I"$src/core" -I"$src/core/chapter" -I"$tmp")
if [[ $target != host ]]; then flags+=(-target "$target" -static); fi
# Both the host tests and the app link this bounded image validator.
if [[ ! -s "$out/libstb.a" || "$src/image.c" -nt "$out/libstb.a" || "$src/core/vendor/stb_image.h" -nt "$out/libstb.a" ]]; then
    zig cc "${flags[@]}" -c "$src/image.c" -o "$tmp/image.o"
    zig ar rcs "$tmp/libstb.a" "$tmp/image.o"
    mv "$tmp/libstb.a" "$out/libstb.a"
fi
objects=()
for file in "$tmp/document.c" "$src/core/protocol/json_util.c" "$src/epub_document.c" "$here/native.c"; do
    obj="$tmp/$(basename "$file" .c).o"
    zig cc "${flags[@]}" -c "$file" -o "$obj"
    objects+=("$obj")
done
zig ar rcs "$tmp/libprojection.a" "${objects[@]}"
mv "$tmp/libprojection.a" "$out/libprojection.a"
