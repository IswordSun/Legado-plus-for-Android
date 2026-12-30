// SPDX-License-Identifier: AGPL-3.0-only
#define _POSIX_C_SOURCE 200809L
#define _DARWIN_C_SOURCE 1
#include "epub.h"
#include "epub_document.h"
#include "protocol/json_util.h"
#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "reader.inc"

// Presentation spans index the unmodified UTF-8 text, including invisible
// definitions and soft wraps. This is also the text hashed by the Kindle.
#include <stdarg.h>
enum { PROJECTION_LIMIT = 8 * 1024 * 1024, IMAGE_LIMIT = 64 };
typedef struct { FILE *out; unsigned char *buffer; size_t bytes; int failed, first; } projection;
typedef struct { char target[2048], file[4096]; } image_path;
typedef struct { image_path paths[IMAGE_LIMIT]; size_t count; } image_table;

// Only use worker-resolved image entries. Never open an XHTML URL or a path
// here. The caller validates image containment under its private book directory.
static int image_entry(const char *json, size_t length, void *context) {
    image_table *t = context;
    if (t->count >= IMAGE_LIMIT) return 0;
    image_path *img = t->paths + t->count;
    if (!kl_core_json_str(json, length, "target", img->target, sizeof(img->target)) && img->target[0] &&
        !kl_core_json_str(json, length, "file", img->file, sizeof(img->file)) && img->file[0]) t->count++;
    return 0;
}

static void output(projection *p, const char *s, size_t length) {
    if (p->failed) return;
    if (length > PROJECTION_LIMIT - p->bytes) { p->failed = 1; return; }
    if (p->buffer) memcpy(p->buffer + p->bytes, s, length);
    else if (fwrite(s, 1, length, p->out) != length) { p->failed = 1; return; }
    p->bytes += length;
}

static void emit(projection *p, const char *fmt, ...) __attribute__((format(printf,2,3)));
static void emit(projection *p, const char *fmt, ...) {
    if (p->failed) return;
    char buf[384];
    va_list args;
    va_start(args, fmt);
    int n = vsnprintf(buf, sizeof(buf), fmt, args);
    va_end(args);
    if (n < 0 || (size_t)n >= sizeof(buf)) p->failed = 1;
    else output(p, buf, (size_t)n);
}

static void quoted(projection *p, const char *value) {
    const char *run = value ? value : "";
    output(p, "\"", 1);
    for (const char *s = run; *s && !p->failed; ++s) {
        unsigned byte = (unsigned char)*s;
        if (byte >= 32 && byte != '"' && byte != '\\') continue;
        output(p, run, (size_t)(s - run));
        if (byte < 32) emit(p, "\\u%04x", byte);
        else emit(p, "\\%c", (int)byte);
        run = s + 1;
    }
    if (!p->failed) output(p, run, strlen(run));
    output(p, "\"", 1);
}

static void begin_array(projection *p, const char *field) {
    emit(p, ",\"%s\":[", field);
    p->first = 1;
}

static void begin_item(projection *p, size_t start) {
    emit(p, "%s{\"start\":%zu", p->first ? "" : ",", start);
    p->first = 0;
}

static int span(projection *p, const kl_core_document *d, size_t start, size_t end) {
    if (p->failed || start >= end || end > d->length || !kl_core_utf8_boundary(d->text, d->length, start) ||
        !kl_core_utf8_boundary(d->text, d->length, end)) return 0;
    begin_item(p, start);
    emit(p, ",\"end\":%zu", end);
    return 1;
}

static void formatting(projection *p, const kl_epub *e) {
    const kl_core_document *d = &e->document;
    begin_array(p, "styles");
    for (size_t i = 0; i < d->glyph_style_count; ++i) {
        const kl_core_glyph_style_span *s = &d->glyph_styles[i];
        if (!span(p, d, s->start, s->end)) continue;
        emit(p, ",\"scale\":%d,\"flags\":%d,\"family\":%d,\"gray\":%d,\"rgb\":%u,\"lineHeight\":%d}",
             s->scale ? s->scale : 1000, s->flags, s->family, s->gray, s->rgb, s->line_height);
    }
    emit(p, "]");
    begin_array(p, "blocks");
    size_t h = 0;
    for (size_t i = 0; i < d->block_count; ++i) {
        const kl_core_document_block *b = &d->blocks[i];
        if (!span(p, d, b->start, b->end)) continue;
        const kl_core_heading_style *s = &b->style;
        while (h < e->heading_count && e->headings[h].start < b->start) ++h;
        if (h < e->heading_count && e->headings[h].start == b->start && e->headings[h].end == b->end)
            s = &e->headings[h];
        if (kl_core_vertical_at(d->vertical_rl,d->flow_breaks,d->flow_count,b->start) && s->paragraph) {
            if (s->left_margin) emit(p, ",\"columnInset\":%d", s->left_margin);
            if (s->column_margin) emit(p, ",\"columnMargin\":%d", s->column_margin);
        }
        emit(p, ",\"kind\":%d,\"level\":%u,\"align\":%d,\"scale\":%d,\"weight\":%d,\"indent\":%d,\"rule\":%d}",
             (int)b->kind, b->level, s->level ? s->align : KL_CORE_ALIGN_LEFT, s->scale ? s->scale : 1000,
             s->weight, s->indent_units, s->rule);
    }
    emit(p, "]");
}

static void resources(projection *p, const kl_epub *e, const image_table *images) {
    const kl_core_document *d = &e->document;
    begin_array(p, "images");
    for (size_t i = 0; i < d->resource_count; ++i) {
        const kl_core_document_resource *r = &d->resources[i];
        if (r->kind != KL_CORE_RESOURCE_IMAGE) continue;
        // Search excludes placeholder text even if the image is absent.
        if (p->buffer) {
            if (span(p, d, r->start, r->end)) emit(p, "}");
            continue;
        }
        if (!r->target) continue;
        for (size_t j = 0; images && j < images->count; ++j) {
            const image_path *img = &images->paths[j];
            if (strcmp(img->target, r->target)) continue;
            if (!span(p, d, r->start, r->end)) break;
            if (kl_core_vertical_at(d->vertical_rl,d->flow_breaks,d->flow_count,r->start)) {
                // CSS width and height refer to the upright bitmap. A long
                // strip of missing characters can be one em wide but five tall.
                int w = (r->sizing.percent & 1) || r->sizing.width >= 0 ? 0 : -r->sizing.width;
                int h = (r->sizing.percent & 2) || r->sizing.height >= 0 ? 0 : -r->sizing.height;
                if (w) emit(p, ",\"widthEm\":%d", w);
                if (h) emit(p, ",\"heightEm\":%d", h);
                int em = w ? w : h;
                if (em && em <= 1500 && h <= 1500 && !(r->sizing.percent & 3))
                    emit(p, ",\"glyphEm\":%d", em);
            }
            emit(p, ",\"width\":%d,\"height\":%d,\"file\":", r->width, r->height);
            quoted(p, img->file);
            emit(p, "}");
            break;
        }
    }
    emit(p, "]");
    if (p->buffer) return;
    begin_array(p, "links");
    for (size_t i = 0; i < d->resource_count; ++i) {
        const kl_core_document_resource *r = &d->resources[i];
        if (r->kind != KL_CORE_RESOURCE_LINK) continue;
        const kl_epub_link *link = find_link(e, r->target);
        if (!link || !span(p, d, r->start, r->end)) continue;
        emit(p, ",\"spine\":%zu,\"fragment\":", link->spine);
        quoted(p, link->fragment);
        emit(p, "}");
    }
    emit(p, "]");
}

static void anchors(projection *p, const kl_core_document *d) {
    begin_array(p, "anchors");
    for (size_t i = 0; i < d->anchor_count; ++i) {
        const kl_core_document_anchor_map *a = &d->anchors[i];
        if (!a->id || !*a->id || !kl_core_utf8_boundary(d->text, d->length, a->text)) continue;
        begin_item(p, a->text);
        emit(p, ",\"id\":");
        quoted(p, a->id);
        emit(p, "}");
    }
    emit(p, "]");
}

static void footnotes(projection *p, const kl_epub *e, const kl_book_notes *notes) {
    const kl_core_document *d = &e->document;
    begin_array(p, "notes");
    size_t marker = 0;
    for (size_t i = 0; i < notes->reference_count; ++i) {
        const kl_core_reader_footnote *n = &notes->references[i];
        if (!span(p, d, n->start, n->end)) continue;
        while (marker < notes->marker_count && notes->markers[marker].start < n->start) ++marker;
        const kl_core_layout_marker *m = marker < notes->marker_count ? &notes->markers[marker] : NULL;
        emit(p, ",\"text\":");
        quoted(p, n->text);
        emit(p, ",\"label\":");
        quoted(p, m && m->start == n->start && m->end == n->end ? m->label : "");
        emit(p, "}");
    }
    emit(p, "]");
    // Merge the sorted list of hidden note definitions and the soft-wrap
    // bitset. Do not emit a second, nested removal inside a note marker.
    begin_array(p, "hidden");
    size_t byte = 0;
    for (size_t i = 0; i <= notes->marker_count; ++i) {
        const kl_core_layout_marker *m = i < notes->marker_count ? &notes->markers[i] : NULL;
        size_t until = m ? m->start : d->length;
        while (e->soft_wraps && byte < until && byte < d->length && !p->failed) {
            if (kl_core_epub_soft_wrap_at(e->soft_wraps, byte) && span(p, d, byte, byte + 1)) emit(p, "}");
            ++byte;
        }
        if (!m) break;
        if (!*m->label && span(p, d, m->start, m->end)) emit(p, "}");
        if (byte < m->end) byte = m->end;
    }
    emit(p, "]");
}

static int save_projection(const char *dest, const kl_epub *e, const kl_book_notes *notes, const image_table *images) {
    size_t length = strlen(dest);
    char *tmp = malloc(length + sizeof(".XXXXXX"));
    if (!tmp) return -1;
    memcpy(tmp, dest, length);
    memcpy(tmp + length, ".XXXXXX", sizeof(".XXXXXX"));
    int fd = mkstemp(tmp);
    if (fd < 0) { free(tmp); return -1; }
    projection p = {.out = fdopen(fd, "wb")};
    int rc = -1;
    if (p.out) {
        const kl_core_document *d = &e->document;
        emit(&p, "{\"document\":\"%016" PRIx64 "\",\"text\":", kl_core_reader_text_hash(d->text, d->length));
        quoted(&p, d->text);
        emit(&p, ",\"verticalRl\":%s", d->vertical_rl ? "true" : "false");
        emit(&p, ",\"verticalLayout\":9");
        if (d->viewport_svg && !e->opening_title[0]) emit(&p, ",\"viewportSvg\":true");
        if (d->flow_count) {
            emit(&p, ",\"flowBreaks\":[");
            for (size_t i=0; i<d->flow_count; i++)
                emit(&p, "%s%zu", i ? "," : "", d->flow_breaks[i]);
            emit(&p, "]");
        }
        emit(&p, ",\"chapterOpening\":{\"number\":");
        quoted(&p, e->opening_number);
        emit(&p, ",\"title\":");
        quoted(&p, e->opening_title);
        emit(&p, "}");
        formatting(&p, e);
        resources(&p, e, images);
        anchors(&p, d);
        footnotes(&p, e, notes);
        begin_array(&p, "endnotes");
        for (size_t i = 0; i < e->endnote_count; ++i) {
            const kl_epub_endnote *ref = &e->endnotes[i];
            if (span(&p, d, ref->start, ref->end))
                emit(&p, ",\"target\":%u,\"targetEnd\":%u}", ref->target, ref->target_end);
        }
        emit(&p, "]");
        emit(&p, "}");
        if (!fclose(p.out) && !p.failed) rc = rename(tmp, dest);
    } else close(fd);
    if (rc) unlink(tmp);
    free(tmp);
    return rc;
}

static int project(const char *json, size_t length, const char *title, const char *dest, unsigned char *scan) {
    int ok;
    char format[16];
    if (!json || !length || length > KL_RESPONSE_LIMIT ||
        kl_core_json_validate_object(json, length) ||
        (kl_core_json_has(json, length, "ok") && (kl_core_json_bool(json, length, "ok", &ok) || !ok)) ||
        kl_core_json_str(json, length, "result.format", format, sizeof(format)) || strcmp(format, "epub")) return -1;
    kl_worker worker = {.reply = (char *)json, .length = length};
    kl_epub epub = {0};
    kl_book_notes notes = {0};
    image_table *images = NULL;
    size_t n = 0;
    char *html = take_encoded_content(&worker, &n);
    int rc = -1;
    if (!html || load_document(&epub, &worker, html, n, title, 0)) goto cleanup;
    if (!scan && epub.document.resource_count && kl_core_json_has(json, length, "result.images")) {
        images = calloc(1, sizeof(*images));
        if (!images || kl_core_json_array_view(json, length, "result.images", image_entry, images)) goto cleanup;
    }
    kl_book_take_epub_notes(&worker, &epub.document, &notes);
    if (scan) {
        projection p = {.buffer = scan};
        emit(&p, "{\"text\":");
        quoted(&p, epub.document.text);
        resources(&p, &epub, NULL);
        footnotes(&p, &epub, &notes);
        // Keep search usable at the reply limit even if anchor metadata
        // would overflow. Leave space for the final closing brace.
        if (epub.document.anchor_count) {
            projection extra = p;
            anchors(&extra, &epub.document);
            if (!extra.failed && extra.bytes < PROJECTION_LIMIT) p = extra;
        }
        emit(&p, "}");
        if (!p.failed) rc = (int)p.bytes;
    } else rc = save_projection(dest, &epub, &notes, images);
cleanup:
    kl_book_notes_close(&notes);
    clear_links(&epub);
    free(epub.headings);
    free(epub.endnotes);
    free(epub.soft_wraps);
    kl_core_document_free(&epub.document);
    free(images);
    free(html);
    return rc;
}

__attribute__((visibility("default")))
int kl_android_project(const char *json, size_t length, const char *title, const char *dest) {
    if (!dest || !*dest) return -1;
    return project(json, length, title, dest, NULL);
}

// Return the size of a single in-memory JSON reply. Never resolve resource
// paths, open images or publish a rendering-cache entry for a text search.
__attribute__((visibility("default")))
int kl_android_search(const char *json, size_t length, unsigned char *out, size_t capacity) {
    if (!out || capacity < PROJECTION_LIMIT) return -1;
    return project(json, length, "", NULL, out);
}
