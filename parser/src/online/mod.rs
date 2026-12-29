// SPDX-License-Identifier: AGPL-3.0-only
//! Deterministic subset of the Kindle rules. Only evaluate selectors over
//! supplied bytes. No network, browser state, filesystem paths or JavaScript.
mod book_link;
mod chapter;
mod html;
mod jsonpath;
mod kindle_java_regex;
mod rule_analyzer;
mod reviews;

// Same declarative checks as Kindle. No requests or source scripts during listing.
#[allow(dead_code)]
mod review_rules {
    include!(concat!(env!("KINDLE_ROOT"), "/engine/review_rules.rs"));
}

use scraper::{ElementRef, Html};
use serde_json::{json, Map, Value};
use std::collections::HashMap;
use std::io::{self, Read, Write};
use sxd_xpath::nodeset::Node;

const LIMIT: usize = 16 * 1024 * 1024;
const SCRIPT: &str = "此书源需要脚本或网页登录，当前暂不支持";
const INVALID: &str = "书源解析规则不完整";
const LARGE: &str = "书源页面或解析结果过大";
const PATTERN: &str = "书源正则表达式不兼容";
type Result<T> = std::result::Result<T, &'static str>;

// The Java side writes four big-endian length-prefixed UTF-8 strings. Returning
// only fixed errors prevents credentials in selectors or the response leaking.
pub(super) fn run() -> io::Result<()> {
    // Limits are process-local. A pathological compound selector must not be
    // able to exhaust the UI process's memory while waiting for its deadline.
    #[cfg(target_os = "linux")]
    unsafe {
        let bytes = 512 * 1024 * 1024;
        let limit = libc::rlimit {
            rlim_cur: bytes,
            rlim_max: bytes,
        };
        libc::setrlimit(libc::RLIMIT_AS, &limit);
    }
    let mut input = io::stdin().lock();
    let mut field = || -> io::Result<String> {
        let mut header = [0; 4];
        input.read_exact(&mut header)?;
        let n = u32::from_be_bytes(header) as usize;
        if n > LIMIT {
            return Err(io::ErrorKind::InvalidData.into());
        }
        let mut bytes = vec![0; n];
        input.read_exact(&mut bytes)?;
        String::from_utf8(bytes).map_err(|_| io::ErrorKind::InvalidData.into())
    };
    let (stage, rule, url, response) = (field()?, field()?, field()?, field()?);
    let result = parse(&stage, &rule, &url, &response)
        .unwrap_or_else(|problem| json!({ "problem": problem }));
    let mut encoded = serde_json::to_vec(&result)?;
    if encoded.len() > LIMIT {
        encoded = serde_json::to_vec(&json!({"problem": LARGE}))?;
    }
    io::stdout().lock().write_all(&encoded)
}

#[derive(Clone, Copy, PartialEq)]
enum Stage {
    Search,
    Info,
    Toc,
    Content,
}
impl Stage {
    fn section(self) -> &'static str {
        match self {
            Self::Search => "ruleSearch",
            Self::Info => "ruleBookInfo",
            Self::Toc => "ruleToc",
            Self::Content => "ruleContent",
        }
    }
    fn aliases(self) -> &'static [(&'static str, &'static str)] {
        match self {
            Self::Search => &[
                ("ruleSearchList", "bookList"),
                ("ruleSearchName", "name"),
                ("ruleSearchAuthor", "author"),
                ("ruleSearchNoteUrl", "bookUrl"),
                ("ruleSearchBookUrl", "bookUrl"),
                ("ruleSearchCoverUrl", "coverUrl"),
                ("ruleSearchIntro", "intro"),
                ("ruleSearchKind", "kind"),
                ("ruleSearchLastChapter", "lastChapter"),
                ("ruleSearchUpdateTime", "updateTime"),
                ("ruleSearchWordCount", "wordCount"),
            ],
            Self::Info => &[
                ("ruleBookInfoInit", "init"),
                ("ruleBookName", "name"),
                ("ruleBookAuthor", "author"),
                ("ruleIntroduce", "intro"),
                ("ruleBookIntro", "intro"),
                ("ruleBookKind", "kind"),
                ("ruleCoverUrl", "coverUrl"),
                ("ruleBookCoverUrl", "coverUrl"),
                ("ruleChapterUrl", "tocUrl"),
                ("ruleBookTocUrl", "tocUrl"),
                ("ruleBookLastChapter", "lastChapter"),
                ("ruleBookUpdateTime", "updateTime"),
                ("ruleBookWordCount", "wordCount"),
            ],
            Self::Toc => &[
                ("ruleChapterList", "chapterList"),
                ("ruleChapterName", "chapterName"),
                ("ruleContentUrl", "chapterUrl"),
                ("ruleChapterUrl", "chapterUrl"),
                ("ruleChapterUrlNext", "nextTocUrl"),
                ("ruleTocUrlNext", "nextTocUrl"),
                ("ruleChapterUpdateTime", "updateTime"),
            ],
            Self::Content => &[
                ("ruleBookContent", "content"),
                ("ruleBookContentReplace", "replaceRegex"),
                ("ruleContentUrlNext", "nextContentUrl"),
                ("ruleContentTitle", "title"),
            ],
        }
    }

    fn rules(self, raw: &str) -> Result<Value> {
        let mut source: Value = serde_json::from_str(raw).map_err(|_| INVALID)?;
        let mut fields = source
            .as_object_mut()
            .ok_or(INVALID)?
            .remove(self.section())
            .unwrap_or_default();
        if let Some(s) = fields.as_str().map(str::trim) {
            fields = if s.is_empty() || s.eq_ignore_ascii_case("null") {
                Value::Null
            } else {
                serde_json::from_str(s).map_err(|_| INVALID)?
            };
        }
        if fields.is_null() {
            fields = json!({});
        }
        if !fields.is_object() {
            return Err(INVALID);
        }
        for &(old, new) in self.aliases() {
            if fields[new].is_null() && source[old].is_string() {
                fields[new] = source[old].take();
            }
        }
        Ok(fields)
    }
}

fn field<'a>(fields: &'a Value, key: &str) -> &'a str {
    fields[key].as_str().unwrap_or_default().trim()
}

fn check(rule: &str) -> Result<()> {
    if rule.len() > 65_536 {
        return Err(LARGE);
    }
    let folded = rule.to_ascii_lowercase();
    if folded.starts_with("js:")
        || ["@js:", "<js>", "@get:", "@put:"]
            .iter()
            .any(|s| folded.contains(s))
        || folded.contains("@webjs:")
    {
        return Err(SCRIPT);
    }
    Ok(())
}

fn bounded(out: &mut String, chunk: &str) -> Result<()> {
    if out.len().saturating_add(chunk.len()) > LIMIT {
        return Err(LARGE);
    }
    out.push_str(chunk);
    Ok(())
}

#[derive(Default)]
struct Patterns<'a>(HashMap<&'a str, fancy_regex::Regex>);

impl<'a> Patterns<'a> {
    fn replace(&mut self, text: String, rule: &'a str, chapter: bool) -> Result<String> {
        self.mapped(text, rule, chapter, &mut chapter::Marks::default())
    }

    fn mapped(
        &mut self,
        mut text: String,
        rule: &'a str,
        chapter: bool,
        marks: &mut chapter::Marks,
    ) -> Result<String> {
        let first = rule.ends_with("###");
        let rule = rule.strip_suffix("###").unwrap_or(rule);
        let mut parts = rule
            .strip_prefix("##")
            .unwrap_or(rule)
            .split("##")
            .peekable();
        while let Some(pattern) = parts.next() {
            if pattern.is_empty() {
                continue;
            }
            let replacement = parts.next().unwrap_or_default();
            let one = first && parts.peek().is_none();
            let entry = match self.0.entry(pattern) {
                std::collections::hash_map::Entry::Occupied(e) => e.into_mut(),
                std::collections::hash_map::Entry::Vacant(e) => {
                    e.insert(kindle_java_regex::compile(pattern).ok_or(PATTERN)?)
                }
            };
            let pieces =
                kindle_java_regex::replacement_pieces(entry, replacement).ok_or(PATTERN)?;
            let mut cursor = 0;
            let mut out = String::new();
            let mut kept = chapter::Marks::default();
            let only_match = one && chapter;
            for captures in entry.captures_iter(&text) {
                let captures = captures.map_err(|_| PATTERN)?;
                let full = captures.get(0).ok_or(PATTERN)?;
                if !only_match {
                    marks.keep(cursor..full.start(), out.len(), &mut kept);
                    bounded(&mut out, &text[cursor..full.start()])?;
                }
                for piece in &pieces {
                    use kindle_java_regex::Piece;
                    match piece {
                        Piece::Text(s) => bounded(&mut out, s)?,
                        Piece::Group(n) => {
                            if let Some(m) = captures.get(*n) {
                                marks.keep(m.start()..m.end(), out.len(), &mut kept);
                                bounded(&mut out, m.as_str())?;
                            }
                        }
                    }
                }
                cursor = full.end();
                if one {
                    break;
                }
            }
            if !only_match {
                marks.keep(cursor..text.len(), out.len(), &mut kept);
                bounded(&mut out, &text[cursor..])?;
            }
            *marks = kept;
            text = out;
        }
        Ok(text)
    }
}

enum Row<'a> {
    Page(&'a Html),
    Html(ElementRef<'a>),
    Json(&'a Value),
    XPath(Node<'a>),
    Captures(regex::Captures<'a>),
}

impl Row<'_> {
    fn read(&self, rule: &str) -> String {
        match self {
            Self::Page(doc) => html::select_text(doc, rule),
            Self::Html(el) => html::select_text_from_element(el, rule),
            Self::Json(value) => jsonpath::jsonpath_text(value, rule),
            Self::XPath(node) => html::select_xpath_field(*node, rule),
            Self::Captures(caps) => {
                let mut out = String::new();
                caps.expand(rule, &mut out);
                return out;
            }
        }
        .unwrap_or_default()
    }

    fn extract(&self, rule: &str, url: &str) -> Result<String> {
        if rule.is_empty() {
            return Ok(String::new());
        }
        if !rule.contains("{{") {
            if rule.starts_with("https://") || rule.starts_with("http://") {
                return Ok(rule.to_string());
            }
            return Ok(self.read(rule));
        }
        // Evaluate only a field reference in a template, never an expression.
        let mut tail = rule;
        let mut out = String::new();
        while let Some((prefix, rest)) = tail.split_once("{{") {
            let (expr, end) = rest.split_once("}}").ok_or(INVALID)?;
            let expr = expr.trim();
            bounded(&mut out, prefix)?;
            if expr == "baseUrl" {
                bounded(&mut out, url)?;
            } else if expr.starts_with(['$', '@', '.']) {
                bounded(&mut out, &self.read(expr))?;
            } else {
                return Err(SCRIPT);
            }
            tail = end;
        }
        bounded(&mut out, tail)?;
        Ok(out)
    }
}

struct Page<'a> {
    stage: Stage,
    rules: &'a Value,
    url: &'a str,
    patterns: Patterns<'a>,
    rows: Vec<Value>,
    size: usize,
}

impl<'a> Page<'a> {
    fn text(&mut self, row: &Row, name: &str) -> Result<String> {
        let rule = field(self.rules, name);
        check(rule)?;
        let (selector, replacement) = split(rule);
        let value = row.extract(selector, self.url)?;
        let value = self.patterns.replace(value, replacement, false)?;
        Ok(value.trim().to_string())
    }
    fn book(&mut self, row: &Row) -> Result<Value> {
        let mut item = Map::new();
        for name in [
            "name",
            "author",
            "bookUrl",
            "intro",
            "coverUrl",
            "lastChapter",
            "kind",
            "wordCount",
            "updateTime",
            "tocUrl",
        ] {
            let value = match self.text(row, name) {
                Ok(s) => s,
                Err(SCRIPT) if !matches!(name, "name" | "bookUrl" | "tocUrl") => continue,
                Err(e) => return Err(e),
            };
            if !value.is_empty() {
                item.insert(
                    name.to_string(),
                    Value::String(if name == "intro" {
                        intro(&value)
                    } else {
                        value
                    }),
                );
            }
        }
        Ok(Value::Object(item))
    }
    fn push(&mut self, row: Row) -> Result<()> {
        let item = if self.stage == Stage::Toc {
            let name = self.text(&row, "chapterName")?;
            let url = self.text(&row, "chapterUrl")?;
            let mut yes = |key| {
                self.text(&row, key).map(|v| {
                    !matches!(v.to_ascii_lowercase().as_str(), "" | "false" | "0" | "null")
                })
            };
            let volume = yes("isVolume")?;
            if url.is_empty() && (!volume || name.is_empty()) {
                return Ok(());
            }
            json!({"name":name,"url":url,"isVolume":volume,"isVip":yes("isVip")?,"isPay":yes("isPay")?})
        } else {
            let item = self.book(&row)?;
            if field(&item, "name").is_empty() || field(&item, "bookUrl").is_empty() {
                return Ok(());
            }
            item
        };
        self.size += serde_json::to_vec(&item).map_err(|_| INVALID)?.len() + 1;
        if self.size > LIMIT || self.rows.len() >= 100_000 {
            return Err(LARGE);
        }
        self.rows.push(item);
        Ok(())
    }
    fn finish(mut self, scope: Row) -> Result<Value> {
        if self.stage == Stage::Info {
            return self.book(&scope);
        }
        let mut data = json!({"reverse":field(self.rules,"chapterList").starts_with('-')});
        data["items"] = Value::Array(std::mem::take(&mut self.rows));
        for key in ["nextTocUrl", "nextPageUrl", "nextUrl"] {
            if field(self.rules, key).is_empty() {
                continue;
            }
            let link = self.text(&scope, key)?;
            if !link.is_empty() {
                data["nextUrl"] = json!(link);
                break;
            }
        }
        Ok(data)
    }
}

fn split(rule: &str) -> (&str, &str) {
    rule_analyzer::find_next_delimiter(rule, &["##"], 0)
        .map_or((rule, ""), |(at, _)| rule.split_at(at))
}

// Only plain text crosses into the shelf. Match the Kindle fragment and
// storage budgets. Keep paragraph boundaries for the Android details panel.
pub(super) fn intro(raw: &str) -> String {
    const MAX_INTRO: usize = 2048;
    let raw = &raw[..raw.floor_char_boundary(32 * 1024)];
    let mut text = String::new();
    if raw.contains(['<', '&']) {
        let doc = Html::parse_fragment(raw);
        let mut stack = vec![(*doc.root_element(), false)];
        while let Some((node, closing)) = stack.pop() {
            if closing {
                text.push('\n');
            } else if let Some(part) = node.value().as_text() {
                text.push_str(part);
            } else if let Some(tag) = node.value().as_element() {
                match tag.name() {
                    "script" | "style" | "template" | "noscript" | "iframe" | "svg" | "object" => {
                        continue
                    }
                    "br" | "div" | "p" | "li" | "hr" | "section" | "blockquote" => {
                        text.push('\n');
                        stack.push((node, true));
                    }
                    _ => {}
                }
                stack.extend(node.children().rev().map(|child| (child, false)));
            }
        }
    } else {
        text.push_str(raw);
    }
    text.retain(|c| {
        (!c.is_control() || c.is_whitespace())
            && !matches!(c, '\u{061c}' | '\u{200b}' | '\u{200e}' | '\u{200f}' |
                '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}' | '\u{feff}')
    });
    let text = text.trim();
    let text = text
        .strip_prefix("简介：")
        .or_else(|| text.strip_prefix("简介:"))
        .unwrap_or(text);
    let mut out = String::new();
    let mut separator = None;
    for c in text.chars() {
        if c.is_whitespace() {
            if !out.is_empty() && separator != Some('\n') {
                separator = Some(if matches!(c, '\r' | '\n') { '\n' } else { ' ' });
            }
            continue;
        }
        if out.len() + usize::from(separator.is_some()) + c.len_utf8() > MAX_INTRO {
            break;
        }
        if let Some(space) = separator.take() {
            out.push(space);
        }
        out.push(c);
    }
    out
}

fn parse(stage: &str, raw: &str, url: &str, response: &str) -> Result<Value> {
    if matches!(stage, "reviewPlan" | "reviewPage") {
        return reviews::run(stage, raw, url, response).map_err(|_| "评论与当前章节或书源规则不匹配");
    }
    if stage == "reviewFlags" {
        let rows: Vec<(String, Value)> = serde_json::from_str(raw).map_err(|_| INVALID)?;
        let flags: Vec<_> = rows.into_iter().map(|(base, rule)| {
            let caps = reviews::capabilities(&base, rule).0;
            let mut names = Vec::new();
            if caps & review_rules::PARAGRAPH != 0 { names.push("paragraphReview"); }
            if caps & review_rules::CHAPTER != 0 { names.push("chapterReview"); }
            names
        }).collect();
        return Ok(json!({"flags": flags}));
    }
    if stage == "bookLink" {
        return Ok(book_link::rank(raw, url, response).unwrap_or_else(|| json!({"url":""})));
    }
    let stage = match stage {
        "search" => Stage::Search,
        "info" => Stage::Info,
        "toc" => Stage::Toc,
        "content" => Stage::Content,
        _ => return Err(INVALID),
    };
    let rules = stage.rules(raw)?;
    let mut ctx = Page {
        stage,
        rules: &rules,
        url,
        patterns: Patterns::default(),
        rows: vec![],
        size: 0,
    };
    let init = field(&rules, "init");
    let list = field(
        &rules,
        if stage == Stage::Toc {
            "chapterList"
        } else {
            "bookList"
        },
    );
    let list = list.strip_prefix(['-', '+']).unwrap_or(list).trim();
    let (content, replace) = split(field(&rules, "content"));
    if !field(&rules, "webJs").is_empty() || !field(&rules, "preUpdateJs").is_empty() {
        return Err(SCRIPT);
    }
    let selector = match stage {
        Stage::Search | Stage::Toc => {
            if list.is_empty() {
                return Err(INVALID);
            }
            list
        }
        Stage::Content => {
            if field(&rules, "content").is_empty() {
                return Err(INVALID);
            }
            check(field(&rules, "content"))?;
            check(field(&rules, "nextContentUrl"))?;
            content
        }
        Stage::Info => [init, field(&rules, "name"), field(&rules, "tocUrl")]
            .into_iter()
            .find(|s| !s.is_empty())
            .unwrap_or_default(),
    };
    check(selector)?;
    if selector.contains("{{") && stage != Stage::Info {
        return Err(SCRIPT);
    }
    check(init)?;
    let body = response.trim_start_matches('\u{feff}');
    let folded = selector.to_ascii_lowercase();
    let xpath =
        folded.starts_with("@xpath:") || selector.starts_with('/') || selector.starts_with("./");
    let json = !xpath
        && !folded.starts_with("@css:")
        && (folded.starts_with("@json:")
            || selector.starts_with('$')
            || body.trim_start().starts_with(['{', '[']));
    let regex = folded.starts_with("@regex:") || selector.starts_with(':');
    if stage == Stage::Content {
        let mut next = None;
        let next_rule = field(&rules, "nextContentUrl");
        let text = if content.is_empty() {
            body.to_string()
        } else if regex {
            let pattern = regex_list(content)?;
            pattern
                .captures_iter(body)
                .filter_map(|c| c.get(1).or_else(|| c.get(0)))
                .map(|s| s.as_str())
                .collect::<Vec<_>>()
                .join("\n")
        } else if json {
            let root: Value = serde_json::from_str(body).map_err(|_| "书源未返回有效 JSON")?;
            next = Some(ctx.text(&Row::Json(&root), "nextContentUrl")?);
            jsonpath::jsonpath_text(&root, content).unwrap_or_default()
        } else if xpath {
            html::select_xpath_chapter(body, content)
        } else {
            let doc = html::parse_document(body);
            next = Some(ctx.text(&Row::Page(&doc), "nextContentUrl")?);
            html::select_all_text(&doc, content).unwrap_or_default()
        };
        if !next_rule.is_empty() && next.is_none() {
            next = Some(if xpath {
                html::select_xpath_document_field(body, next_rule).unwrap_or_default()
            } else {
                ctx.text(&Row::Page(&html::parse_document(body)), "nextContentUrl")?
            });
        }
        let (text, mut marks) =
            chapter::render(ctx.patterns.replace(text, replace, true)?, body, url);
        let cleanup = field(&rules, "replaceRegex");
        check(cleanup)?;
        let text = ctx.patterns.mapped(text, cleanup, true, &mut marks)?;
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return Err("未匹配到章节正文，请检查书源");
        }
        let mut data = if trimmed.len() == text.len() {
            marks.finish(&text)
        } else {
            let start = text.len() - text.trim_start().len();
            let mut kept = chapter::Marks::default();
            marks.keep(start..start + trimmed.len(), 0, &mut kept);
            kept.finish(trimmed)
        };
        if let Some(link) = next.filter(|s| !s.is_empty()) {
            data["nextUrl"] = json!(link);
        }
        return Ok(data);
    }
    if regex && !list.is_empty() {
        for cap in regex_list(list)?.captures_iter(body) {
            ctx.push(Row::Captures(cap))?;
        }
        return ctx.finish(Row::Page(&html::parse_document(body)));
    }
    if json {
        let root: Value = serde_json::from_str(body).map_err(|_| "书源未返回有效 JSON")?;
        let scope = if init.is_empty() {
            &root
        } else {
            jsonpath::select_elements(&root, init)
                .into_iter()
                .next()
                .unwrap_or(&root)
        };
        if !list.is_empty() {
            for row in jsonpath::jsonpath_rows(scope, list) {
                ctx.push(Row::Json(&row))?;
            }
        }
        return ctx.finish(Row::Json(scope));
    }
    if xpath {
        let root = html::parse_xpath_document(body).ok_or("书源未返回可解析的页面")?;
        let root = Node::Root(root.as_document().root());
        let scope = if init.is_empty() {
            root
        } else {
            html::select_xpath_nodes(root, init)
                .into_iter()
                .next()
                .unwrap_or(root)
        };
        if !list.is_empty() {
            for row in html::select_xpath_nodes(scope, list) {
                ctx.push(Row::XPath(row))?;
            }
        }
        return ctx.finish(Row::XPath(scope));
    }
    let mut doc = html::parse_document(body);
    if !init.is_empty() {
        doc = html::selected_document(&doc, init);
    }
    if !list.is_empty() {
        for row in html::select_list(&doc, list) {
            ctx.push(Row::Html(row))?;
        }
    }
    ctx.finish(Row::Page(&doc))
}

fn regex_list(raw: &str) -> Result<regex::Regex> {
    let pattern = raw.split_once(':').map(|(_, p)| p).ok_or(INVALID)?;
    regex::RegexBuilder::new(pattern)
        .size_limit(512 * 1024)
        .build()
        .map_err(|_| PATTERN)
}

#[cfg(test)]
mod tests;
