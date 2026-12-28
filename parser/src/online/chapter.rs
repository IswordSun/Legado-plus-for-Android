// SPDX-License-Identifier: AGPL-3.0-only
//! Project selected HTML onto the same UTF-8 prose used for Kindle progress.
//! Keep generated image lines separate from identical words written by an author.
use scraper::{ElementRef, Html, Selector};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::ops::Range;
use std::rc::Rc;

const LABEL: &str = "〔插图〕";
const MAX_IMAGES: usize = 8;
const MAX_NOTES: usize = 512;
const MAX_NOTE_BYTES: usize = 2048;

#[derive(Clone)]
enum Detail {
    Image { url: Rc<str>, join: Option<String> },
    Note(Rc<str>),
}

#[derive(Default)]
pub(super) struct Marks(Vec<(Range<usize>, Detail)>);

impl Marks {
    // A replacement may reorder captures. Only retain marks which are fully
    // contained in copied source bytes, never infer them from generated text.
    pub(super) fn keep(&self, range: Range<usize>, at: usize, into: &mut Marks) {
        if self.0.is_empty() || range.is_empty() {
            return;
        }
        let start = self.0.partition_point(|(s, _)| s.start < range.start);
        for (span, detail) in &self.0[start..] {
            if span.start >= range.end || into.0.len() >= MAX_NOTES + MAX_IMAGES {
                break;
            }
            if span.end <= range.end {
                into.0.push((
                    at + (span.start - range.start)..at + (span.end - range.start),
                    detail.clone(),
                ));
            }
        }
    }

    pub(super) fn finish(self, text: &str) -> Value {
        let mut body = String::with_capacity(text.len());
        let mut images = Vec::new();
        let mut refs = Vec::new();
        let mut pos = 0;
        let mut notes = 0;
        let mut iter = self.0.into_iter().peekable();
        while let Some((span, item)) = iter.next() {
            if span.start < pos {
                continue;
            }
            match item {
                Detail::Note(note) => {
                    if refs.len() < MAX_NOTES && notes + note.len() <= 65536 {
                        let start = body.len() + span.start - pos;
                        notes += note.len();
                        refs.push(json!({"start":start,"end":start+span.len(),"text":&*note}));
                    }
                }
                Detail::Image { url, mut join } => {
                    let start = span.start.saturating_sub(1);
                    if start < pos || (span.start > 0 && text.as_bytes()[start] != b'\n') {
                        continue;
                    }
                    let mut urls = vec![url];
                    let mut end = span.end;
                    while let Some((next, Detail::Image { .. })) = iter.peek() {
                        if text.get(end..next.start) != Some("\n") {
                            break;
                        }
                        if let Some((next, Detail::Image { url, join: gap })) = iter.next() {
                            end = next.end;
                            urls.push(url);
                            join = gap;
                        }
                    }
                    if end != text.len() && text.as_bytes()[end] != b'\n' {
                        continue;
                    }
                    body.push_str(&text[pos..start]);
                    for url in urls.into_iter().take(MAX_IMAGES - images.len()) {
                        images.push(json!({"offset":body.len(),"url":&*url}));
                    }
                    if start != 0 && end != text.len() {
                        body.push_str(join.as_deref().unwrap_or("\n"));
                    }
                    pos = (end + 1).min(text.len());
                }
            }
        }
        body.push_str(&text[pos..]);
        let mut data = json!({});
        data["text"] = Value::String(body);
        if !images.is_empty() {
            data["images"] = Value::Array(images);
        }
        if !refs.is_empty() {
            data["references"] = Value::Array(refs);
        }
        data
    }
}

fn image(tag: ElementRef<'_>, page: &str) -> Option<Rc<str>> {
    if tag.attr("hidden").is_some()
        || tag.attr("aria-hidden") == Some("true")
        || ["width", "height"].iter().any(|a| {
            tag.attr(a)
                .and_then(|v| v.trim().trim_end_matches("px").parse::<u32>().ok())
                .is_some_and(|n| n < 24)
        })
    {
        return None;
    }
    let src = ["data-src", "data-original", "src"]
        .iter()
        .filter_map(|name| tag.attr(name))
        .map(str::trim)
        .find(|s| !s.is_empty() && !s.starts_with('#'))?;
    if src.starts_with("data:image/") {
        let (_, payload) = src.split_once(";base64,")?;
        if payload.is_empty() || payload.len() > (256usize * 1024).div_ceil(3) * 4 {
            return None;
        }
    } else {
        // Only count viable links against the eight placements. The HTTP
        // client resolves the URL and enforces the actual origin at each hop.
        if src.len() > 4096 || src.contains('\\') || src.chars().any(char::is_control) {
            return None;
        }
        let authority = |s: &str| {
            s.split(['/', '?', '#'])
                .next()
                .unwrap_or_default()
                .to_ascii_lowercase()
        };
        let (scheme, rest) = page.split_once("://")?;
        if let Some(host) = src.strip_prefix("//") {
            if authority(host) != authority(rest) {
                return None;
            }
        } else if src.split(['/', '?', '#']).next()?.contains(':') {
            let (protocol, host) = src.split_once("://")?;
            if !protocol.eq_ignore_ascii_case(scheme) || authority(host) != authority(rest) {
                return None;
            }
        }
    }
    Some(Rc::from(src))
}

fn semantic(el: ElementRef<'_>, role: &str, kind: &str) -> bool {
    [("role", role), ("epub:type", kind)]
        .into_iter()
        .any(|(attr, token)| {
            el.attr(attr)
                .is_some_and(|s| s.split_ascii_whitespace().any(|v| v == token))
        })
}

fn definitions(doc: &Html) -> HashMap<&str, Option<ElementRef<'_>>> {
    let mut ids = HashMap::new();
    for node in doc.select(&Selector::parse("[id]").unwrap()) {
        if let Some(id) = node.attr("id") {
            ids.entry(id)
                .and_modify(|v| *v = None)
                .or_insert(Some(node));
        }
    }
    ids
}

fn reference(
    link: ElementRef<'_>,
    definition: ElementRef<'_>,
    label: &str,
    budget: &mut usize,
) -> Option<Rc<str>> {
    let semantic_pair = semantic(link, "doc-noteref", "noteref")
        && semantic(definition, "doc-footnote", "footnote");
    let wiki = link.parent().and_then(ElementRef::wrap).is_some_and(|p| {
        p.value().name() == "sup" && p.value().classes().any(|c| c == "reference")
    });
    if !semantic_pair
        && !wiki
        && !definition
            .value()
            .classes()
            .any(|class| matches!(class, "note" | "footnote"))
    {
        return None;
    }
    let digits = label.trim_matches(['[', ']', '(', ')', '［', '］', '〔', '〕']);
    if digits.is_empty() || digits.len() > 5 || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    *budget = budget.checked_sub(1)?;
    let reference = link
        .attr("id")
        .or_else(|| link.parent().and_then(ElementRef::wrap)?.attr("id"));
    let mut note = String::new();
    let mut reciprocal = false;
    for node in definition.descendants() {
        let Some(t) = node.value().as_text() else {
            continue;
        };
        if node.ancestors().filter_map(ElementRef::wrap).any(|e| {
            if reference.is_some()
                && e.attr("href").and_then(|href| href.strip_prefix('#')) == reference
            {
                reciprocal = true;
                return true;
            }
            matches!(
                e.value().name(),
                "script" | "style" | "noscript" | "template"
            ) || semantic(e, "doc-backlink", "backlink")
        }) {
            continue;
        }
        if note.len() + t.len() > MAX_NOTE_BYTES {
            return None;
        }
        note.push_str(t);
    }
    if !semantic_pair && !reciprocal {
        return None;
    }
    let note = note.split_whitespace().collect::<Vec<_>>().join(" ");
    if note.is_empty() {
        return None;
    }
    let value = format!("[{digits}] {note}");
    (value.len() <= MAX_NOTE_BYTES).then(|| Rc::from(value))
}

// A text extractor has already dropped the anchors. Recover a link only
// when its paragraph and its label each have an unambiguous location.
fn plain_references(source: &str, text: &str) -> Marks {
    let mut refs = Marks::default();
    if !source.contains("href") || !source.contains('#') || !source.contains("note") {
        return refs;
    }
    let doc = Html::parse_document(source);
    let ids = definitions(&doc);
    let mut budget = 2 * MAX_NOTES;
    let mut bytes = 0;
    let unique = |haystack: &str, needle: &str| {
        let mut hits = haystack.match_indices(needle);
        let first = hits.next()?.0;
        hits.next().is_none().then_some(first)
    };
    for link in doc.select(&Selector::parse("a[href^='#']").unwrap()) {
        if budget == 0 || refs.0.len() >= MAX_NOTES || bytes >= 65536 {
            break;
        }
        let Some(id) = link.attr("href").and_then(|s| s.strip_prefix('#')) else {
            continue;
        };
        let Some(Some(target)) = ids.get(id) else {
            continue;
        };
        let Some(label) = super::html::extract_text(&link, "text") else {
            continue;
        };
        let Some(note) = reference(link, *target, &label, &mut budget) else {
            continue;
        };
        let Some(block) = link.ancestors().filter_map(ElementRef::wrap).find(|el| {
            matches!(
                el.value().name(),
                "p" | "dd" | "div" | "li" | "article" | "section"
            )
        }) else {
            continue;
        };
        let Some(context) = super::html::extract_text(&block, "text") else {
            continue;
        };
        let Some(within) = unique(&context, &label) else {
            continue;
        };
        let Some(at) = unique(text, &context) else {
            continue;
        };
        let start = at + within;
        if refs.0.last().is_some_and(|(range, _)| range.end > start) {
            continue;
        }
        bytes += note.len();
        refs.0
            .push((start..start + label.len(), Detail::Note(note)));
    }
    refs
}

pub(super) fn render(selected: String, source: &str, page: &str) -> (String, Marks) {
    if !selected.contains('<') || !selected.contains('>') {
        let refs = plain_references(source, &selected);
        return (selected, refs);
    }
    let doc = Html::parse_fragment(&selected);
    let rich = !page.is_empty();
    let notes = rich && selected.contains("href") && selected.contains('#');
    let full = (notes && !source.trim_start().starts_with(['{', '[']) && source.contains("id"))
        .then(|| Html::parse_document(source));
    let mut ids = if notes {
        definitions(&doc)
    } else {
        HashMap::new()
    };
    if let Some(original) = &full {
        for (key, value) in definitions(original) {
            ids.entry(key).or_insert(value);
        }
    }
    let mut stack: Vec<_> = doc
        .root_element()
        .children()
        .rev()
        .map(|n| (n, None))
        .collect();
    let mut raw = String::new();
    let mut pictures = Vec::new();
    let mut references = Marks::default();
    let mut markup = false;
    let mut budget = 2 * MAX_NOTES;
    let mut note_bytes = 0;
    while let Some((node, closing)) = stack.pop() {
        if let Some(t) = node.value().as_text() {
            // Normalize spaces before recording UTF-8 positions, including
            // those in an inline image's join or before a numeric footnote.
            raw.extend(t.chars().map(|ch| match ch {
                '\u{2002}' | '\u{2003}' | '\u{00a0}' => ' ',
                _ => ch,
            }));
            continue;
        }
        let Some(el) = ElementRef::wrap(node) else {
            continue;
        };
        markup = true;
        let tag = el.value().name();
        if let Some(start) = closing {
            if tag != "a" {
                raw.push('\n');
            } else if budget > 0 && references.0.len() < MAX_NOTES && note_bytes < 65536 {
                let target = el
                    .attr("href")
                    .and_then(|href| href.strip_prefix('#'))
                    .and_then(|id| ids.get(id))
                    .and_then(|v| *v);
                if let Some(t) = target {
                    if let Some(note) = reference(el, t, &raw[start..], &mut budget) {
                        note_bytes += note.len();
                        references.0.push((start..raw.len(), Detail::Note(note)));
                    }
                }
            }
            continue;
        }
        match tag {
            "script" | "style" | "noscript" | "template" => continue,
            "img" if rich && pictures.len() < MAX_IMAGES => {
                if let Some(url) = image(el, page) {
                    pictures.push((raw.len(), url));
                }
            }
            "a" if !ids.is_empty() => stack.push((node, Some(raw.len()))),
            "article" | "div" | "p" | "br" | "hr" | "h1" | "h2" | "h3" | "h4" | "h5" | "h6"
            | "dd" | "dl" => {
                raw.push('\n');
                stack.push((node, Some(raw.len())));
            }
            _ => {}
        }
        stack.extend(node.children().rev().map(|n| (n, None)));
    }
    if !markup {
        return (selected, Marks::default());
    }
    // Split only at selected images. The short space run on the two sides
    // rejoins inline words; a block boundary always restores a single LF.
    let mut out = String::with_capacity(raw.len());
    let mut marks = Marks::default();
    let mut start = 0;
    let mut gap: Option<String> = None;
    for (end, picture) in pictures
        .into_iter()
        .map(|(at, url)| (at, Some(url)))
        .chain(std::iter::once((raw.len(), None)))
    {
        let part = &raw[start..end];
        let leading = &part[..part.len() - part.trim_start().len()];
        gap = gap.filter(|s| !leading.contains('\n') && leading.len() + s.len() <= 48);
        if let Some(s) = &mut gap {
            s.push_str(leading);
        }
        if !part.trim().is_empty() {
            if let Some((_, Detail::Image { join, .. })) = marks.0.last_mut() {
                *join = gap.take();
            }
            for line in part.lines().map(str::trim).filter(|l| !l.is_empty()) {
                if !out.is_empty() {
                    out.push('\n');
                }
                let base = line.as_ptr() as usize - raw.as_ptr() as usize;
                references.keep(base..base + line.len(), out.len(), &mut marks);
                out.push_str(line);
            }
            let trailing = &part[part.trim_end().len()..];
            gap = (!trailing.contains('\n') && trailing.len() <= 48).then(|| trailing.to_string());
        }
        if let Some(url) = picture {
            if !out.is_empty() {
                out.push('\n');
            }
            let at = out.len();
            out.push_str(LABEL);
            marks
                .0
                .push((at..out.len(), Detail::Image { url, join: None }));
        }
        start = end;
    }
    (out, marks)
}
