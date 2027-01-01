// SPDX-License-Identifier: AGPL-3.0-only
//! Only authored rules may supply scripts. Ordinary response and request
//! builders have no I/O by default. The app can opt into framed callbacks
//! for declared libraries and a bounded sequence of same-origin requests.
mod book_link;
mod fields;
mod web_font {
    include!(concat!(env!("KINDLE_ROOT"), "/engine/rules/web_font.rs"));
}
mod chapter;
use crate::kindle_java_regex;
include!(concat!(env!("OUT_DIR"), "/source_modules.rs"));
mod js;
mod reviews;
use js::{Input, RowDocument, Scripts};
use rule_analyzer::{chapter_js_step, detect_mode, split_field_replacement, ParseMode};

// Adapters for the shared JavaScript selector helpers. No fetch or navigation.
mod rule_engine {
    pub(super) fn apply_legado_regex(text: &str, rule: &str) -> String {
        super::Patterns::default()
            .replace(text.to_owned(), rule, false)
            .unwrap_or_default()
    }

    pub(super) fn resolve_url(base: &str, address: &str) -> String {
        url::Url::parse(base)
            .and_then(|u| u.join(&address.replace("&amp;", "&")))
            .map(String::from)
            .unwrap_or_default()
    }
}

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
const SCRIPT: &str = "书源脚本执行失败或需要网页环境";
const BAD_JSON: &str = "书源未返回有效 JSON";
const INVALID: &str = "书源解析规则不完整";
const LARGE: &str = "书源页面或解析结果过大";
const PATTERN: &str = "书源正则表达式不兼容";
type Result<T> = std::result::Result<T, &'static str>;

// Four length-prefixed UTF-8 fields. For ordinary stages prefixed with "+",
// a private variable snapshot follows. contentNext appends a boundary,
// contentPage appends the original catalogue context as a single JSON field. Returning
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
    let (stage, host) = match stage.as_bytes().first() {
        Some(b'!') => (&stage[1..], Some(false)),
        Some(b'~') => (&stage[1..], Some(true)),
        _ => (stage.as_str(), None),
    };
    js::HOST.with(|v| v.set(host));
    let output = |result: Value| -> io::Result<()> {
        let mut encoded = serde_json::to_vec(&result)?;
        if encoded.len() > LIMIT {
            encoded = serde_json::to_vec(&json!({"problem":LARGE}))?;
        }
        let mut writer = io::stdout().lock();
        if host.is_some() {
            writer.write_all(&0u32.to_be_bytes())?;
        }
        writer.write_all(&encoded)
    };
    if stage == "webAuthorization" {
        drop(input);
        return output(
            web_authorization(&rule, &url, &response, host == Some(true))
                .unwrap_or_else(|_| json!({"problem":"授权站点或书源回调验证失败，请重新登录"})),
        );
    }
    if matches!(stage, "sourceHost" | "privateHeader") {
        drop(input);
        let parsed = js::request::source_metadata(&stage, &rule, &url, &response)
            .unwrap_or_else(|problem| json!({"problem":problem}));
        return output(parsed);
    }
    if stage == "loginForm" {
        drop(input);
        return js::login::run(&rule, &url);
    }
    let result = if let Some(stage) = stage.strip_prefix('+') {
        let interactive = stage.starts_with('>');
        let stage = stage.strip_prefix('>').unwrap_or(stage);
        if !matches!(
            stage,
            "request" | "search" | "info" | "toc" | "infoPage" | "tocPage" | "content" | "contentNext" | "contentPage"
        ) {
            return Err(io::ErrorKind::InvalidData.into());
        }
        let state = js::state::Local::load(&field()?)?;
        let (stage, next) = match stage {
            "contentNext" => ("content", field()?),
            "contentPage" | "infoPage" | "tocPage" => (stage, field()?),
            _ => (stage, String::new()),
        };
        drop(input);
        if interactive {
            if host.is_none() {
                return Err(io::ErrorKind::InvalidData.into());
            }
            state.connect(js::request_page);
        }
        let parsed = parse_scoped(stage, &rule, &url, &response, &next, state.clone());
        state.finish(parsed)
    } else if stage == "loginError" {
        Ok(json!({"required": js::login_error_body(&response)}))
    } else if stage == "checkedPage" {
        let info = field()?;
        drop(input);
        js::request::run(
            "loginCheck",
            &rule,
            &url,
            &response,
            Some(&info),
            Default::default(),
        )
    } else if matches!(stage, "contentNext" | "contentPage" | "infoPage" | "tocPage") {
        let next = field()?;
        drop(input);
        let stage = if stage == "contentNext" { "content" } else { stage };
        parse_with_boundary(stage, &rule, &url, &response, &next)
    } else {
        drop(input);
        parse(stage, &rule, &url, &response)
    }
    .unwrap_or_else(|problem| json!({ "problem": problem }));
    output(result)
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

    fn rules(self, mut source: Value) -> Result<(Value, Scripts)> {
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
        Ok((
            fields,
            Scripts::from_source(&mut source, self == Stage::Toc),
        ))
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
        || rule_analyzer::find_next_delimiter(
            &folded,
            &["@js:", "<js>", "@get:", "@put:", "@webjs:"],
            0,
        )
        .is_some()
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
    Page(&'a Html, Option<&'a str>),
    Html(ElementRef<'a>, &'a RowDocument),
    Json(&'a Value),
    XPath(Node<'a>),
    Captures(regex::Captures<'a>),
}

impl Row<'_> {
    fn read(&self, rule: &str) -> String {
        match self {
            Self::Page(doc, _) if rule.starts_with("//") || html::explicit_xpath(rule).is_some() => {
                html::select_xpath_document_field(&doc.html(),rule)
            }
            Self::Html(el, _) if rule.starts_with("//") || html::explicit_xpath(rule).is_some() => {
                html::select_xpath_document_field(&el.html(),rule)
            }
            Self::Page(doc, _) => html::select_text(doc, rule),
            Self::Html(el, _) => html::select_text_from_element(el, rule),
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

    fn markup(&self) -> String {
        match self {
            Self::Html(el, _) => el.html(),
            Self::Page(doc, original) => original.map_or_else(|| doc.html(), str::to_owned),
            Self::Json(v) => v.to_string(),
            Self::XPath(node) => node.string_value(),
            Self::Captures(caps) => caps.get(0).map_or("", |v| v.as_str()).to_owned(),
        }
    }

    fn extract(&self, rule: &str, url: &str, mut scripts: Option<&mut Scripts>) -> Result<String> {
        if rule.is_empty() {
            return Ok(String::new());
        }
        if !rule.contains("{{") {
            if (rule.starts_with("https://") || rule.starts_with("http://"))
                && !(matches!(self, Self::Json(_)) && rule.contains("{$"))
            {
                return Ok(rule.to_string());
            }
            return Ok(self.read(rule));
        }
        // Expand authored field templates once. Pagination passes no script
        // context, and cannot evaluate an expression from a response URL.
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
            } else if let Some(scripts) = scripts.as_deref_mut() {
                bounded(&mut out, &fields::expression(self,expr,url,scripts)?)?;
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
    public_toc: bool,
    rules: &'a Value,
    url: &'a str,
    patterns: Patterns<'a>,
    scripts: Scripts,
    rows: Vec<Value>,
    size: usize,
}

impl<'a> Page<'a> {
    fn text(&mut self, row: &Row, name: &str) -> Result<String> {
        let rule = field(self.rules, name);
        if rule.is_empty() {
            return Ok(String::new());
        }
        if rule.len() > 65536 {
            return Err(LARGE);
        }
        let step = chapter_js_step(rule);
        let head = step.map_or(rule, |(field, _, _)| field);
        let (selector, before) = split_field_replacement(head);
        let mut value = if selector.is_empty() && step.is_some() {
            row.markup()
        } else {
            fields::select(row, selector, self.url, &mut self.scripts)?
        };
        if let Some(regex) = before {
            value = self.patterns.replace(value, regex, false)?;
        }
        if let Some((_, code, tail)) = step {
            let (code, suffix) = split_field_replacement(code);
            let (template, after) = split_field_replacement(tail);
            check(tail)?;
            let original;
            let mut kind = Input::Text;
            let document = if selector.is_empty() && before.is_none() {
                kind = match row {
                    Row::Json(v) if v.is_object() || v.is_array() => Input::Json(v),
                    Row::Html(el, doc) => Input::Element(doc, el.id()),
                    _ => Input::Text,
                };
                value.as_str()
            } else {
                original = row.markup();
                original.as_str()
            };
            let code = rule_analyzer::script_fields(code);
            let result = self.scripts.text(&code, &value, document, self.url, kind)?;
            value = if template.is_empty() {
                result
            } else {
                // The returned text is data, so do not rescan it for rules.
                let mut rendered = String::new();
                let mut parts = template.split("{{result}}");
                bounded(&mut rendered, parts.next().unwrap_or_default())?;
                for part in parts {
                    bounded(&mut rendered, &result)?;
                    bounded(&mut rendered, part)?;
                }
                rendered
            };
            if let Some(regex) = after.or(suffix) {
                value = self.patterns.replace(value, regex, false)?;
            }
        }
        Ok(value.trim().to_string())
    }

    fn scripted_list(&mut self, scope: list::Scope<'_>, rule: &str, body: &str) -> Result<()> {
        let mut problem = SCRIPT;
        let rows = list::select(scope, rule, body, |script, input, last| {
            self.scripts
                .list(script, input, body, self.url, last)
                .map_err(|p| {
                    problem = p;
                    anyhow::anyhow!(p)
                })
        })
        .map_err(|_| problem)?;
        match rows {
            list::Rows::Data(items) => {
                for item in &items {
                    self.push(Row::Json(item))?;
                }
            }
            list::Rows::Nodes(doc, ids) => {
                for id in ids {
                    if let Some(el) = doc.tree.get(id).and_then(ElementRef::wrap) {
                        self.push(Row::Html(el, &doc))?;
                    }
                }
            }
            list::Rows::XPath(input, path) => {
                let doc = html::parse_xpath_document(&input).ok_or(INVALID)?;
                let root = Node::Root(doc.as_document().root());
                for node in html::select_xpath_nodes(root, &path) {
                    self.push(Row::XPath(node))?;
                }
            }
        }
        Ok(())
    }

    // Only advance through script steps in the rule. A script result is a
    // new page for the next selector, never a new instruction.
    fn transform(&mut self, mut rule: &'a str, body: &str, chapter: bool) -> Result<String> {
        if rule.len() > 65536 {
            return Err(LARGE);
        }
        let mut current = std::borrow::Cow::Borrowed(body);
        let mut steps = 0;
        while !rule.is_empty() {
            steps += 1;
            if steps > 32 {
                return Err(LARGE);
            }
            let step = chapter_js_step(rule);
            let head = step.map_or(rule, |(field, _, _)| field);
            check(head)?;
            let (selector, replace) = split_field_replacement(head);
            if selector.contains("{{") {
                return Err(SCRIPT);
            }
            if !selector.is_empty() {
                let v = match detect_mode(selector, &current) {
                    ParseMode::Regex => regex_list(selector)?
                        .captures_iter(&current)
                        .filter_map(|c| c.get(1).or_else(|| c.get(0)))
                        .map(|s| s.as_str())
                        .collect::<Vec<_>>()
                        .join("\n"),
                    ParseMode::JsonPath => {
                        let root: Value = serde_json::from_str(&current).map_err(|_| BAD_JSON)?;
                        jsonpath::jsonpath_text(&root, selector).unwrap_or_default()
                    }
                    ParseMode::XPath => html::select_xpath_chapter(&current, selector),
                    ParseMode::Css => {
                        let doc = html::parse_document(&current);
                        if chapter {
                            html::select_all_text(&doc, selector).unwrap_or_default()
                        } else {
                            html::selected_document(&doc, selector).html()
                        }
                    }
                    ParseMode::Js => return Err(SCRIPT),
                };
                current = std::borrow::Cow::Owned(v);
            }
            if let Some(regex) = replace {
                current = std::borrow::Cow::Owned(self.patterns.replace(
                    current.into_owned(),
                    regex,
                    chapter,
                )?);
            }
            let Some((_, code, tail)) = step else {
                break;
            };
            let kind = if chapter && tail.is_empty() {
                Input::Chapter
            } else {
                Input::Text
            };
            current =
                std::borrow::Cow::Owned(self.scripts.text(code, &current, body, self.url, kind)?);
            rule = tail;
        }
        Ok(current.into_owned())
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
        if let Some(values) = self.scripts.fields.snapshot() {
            item.insert("__bookFields".to_owned(), values);
        }
        Ok(Value::Object(item))
    }
    fn push(&mut self, row: Row) -> Result<()> {
        self.scripts.fields.clear();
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
            let mut item = json!({"name":name,"url":url,"isVolume":volume,"isVip":yes("isVip")?,"isPay":yes("isPay")?});
            if let Row::Json(entry) = &row {
                if self.public_toc && entry.get("web_preview").and_then(Value::as_bool) == Some(true) {
                    item["webPreview"] = Value::Bool(true);
                }
            }
            for (selector, key) in [("volGroup","volume"), ("updateTime","updateTime")] {
                match self.text(&row, selector) {
                    Ok(v) if !v.is_empty() => item[key] = Value::String(v),
                    Ok(_) | Err(SCRIPT) => {},
                    Err(e) => return Err(e),
                }
            }
            item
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
    // Resolve against the unmodified response. A script-only rule receives
    // the original string, a selector + script receives an array of links.
    fn links(
        &mut self,
        rule: &'a str,
        body: &str,
        scope: Option<&Row>,
        boundary: Option<&str>,
    ) -> Result<Vec<String>> {
        if rule.is_empty() {
            return Ok(Vec::new());
        }
        if rule.len() > 65536 {
            return Err(LARGE);
        }
        let step = rule_analyzer::page_link_script(rule).map_err(|_| SCRIPT)?;
        let head = step.map_or(rule, |(selector, _)| selector);
        check(head)?;
        let (selector, replace) = split_field_replacement(head);
        let mut values = if selector.is_empty() {
            Vec::new()
        } else if selector.starts_with("http://") || selector.starts_with("https://") {
            vec![selector.to_owned()]
        } else if selector.contains("{{") {
            let row = match scope {
                Some(row) => row.extract(selector, self.url, None)?,
                None if detect_mode(selector, body) == ParseMode::JsonPath => {
                    Row::Json(&serde_json::from_str(body).map_err(|_| BAD_JSON)?)
                        .extract(selector, self.url, None)?
                }
                None => Row::Page(&html::parse_document(body), Some(body)).extract(selector, self.url, None)?,
            };
            vec![row]
        } else if let (None, Some(Row::Json(root))) = (step, scope) {
            list::json_links(root, rule_analyzer::strip_mode_prefix(selector))
        } else if let (None, Some(Row::Page(doc, _))) = (step, scope) {
            html::select_text_list(doc, selector)
        } else {
            list::page_links(body, selector)
        };
        if values.len() > 4096 {
            return Err(LARGE);
        }
        let mut bytes = 0;
        for value in &mut values {
            if let Some(regex) = replace {
                *value = self.patterns.replace(std::mem::take(value), regex, false)?;
            }
            bytes += value.len();
            if bytes > 4 * 1024 * 1024 {
                return Err(LARGE);
            }
        }
        if let Some((_, script)) = step {
            let selected = (!head.is_empty()).then_some(values);
            values = self
                .scripts
                .links(script, selected, body, self.url, boundary)?;
        }
        Ok(values
            .into_iter()
            .filter_map(|link| {
                let link = link.trim();
                (!link.is_empty()).then(|| link.to_owned())
            })
            .collect())
    }

    fn finish(mut self, scope: Row, body: &str) -> Result<Value> {
        if self.stage == Stage::Info {
            return self.book(&scope);
        }
        self.scripts.fields.clear();
        let mut data = json!({"reverse":field(self.rules,"chapterList").starts_with('-')});
        data["items"] = Value::Array(std::mem::take(&mut self.rows));
        for key in ["nextTocUrl", "nextPageUrl", "nextUrl"] {
            if field(self.rules, key).is_empty() {
                continue;
            }
            if self.stage == Stage::Toc {
                let links = self.links(field(self.rules, key), body, Some(&scope), None)?;
                if !links.is_empty() {
                    attach_links(&mut data, links);
                    break;
                }
            } else {
                let link = self.text(&scope, key)?;
                if !link.is_empty() {
                    data["nextUrl"] = json!(link);
                    break;
                }
            }
        }
        Ok(data)
    }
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

fn attach_links(data: &mut Value, links: Vec<String>) {
    if let Some(first) = links.first() {
        data["nextUrl"] = json!(first);
        if links.len() > 1 {
            data["nextUrls"] = json!(links);
        }
    }
}

fn parse(stage: &str, raw: &str, url: &str, response: &str) -> Result<Value> {
    parse_with_boundary(stage, raw, url, response, "")
}

fn parse_with_boundary(
    stage: &str,
    raw: &str,
    url: &str,
    response: &str,
    next_chapter: &str,
) -> Result<Value> {
    parse_scoped(stage, raw, url, response, next_chapter, Default::default())
}

fn parse_scoped(
    stage: &str,
    raw: &str,
    url: &str,
    response: &str,
    next_chapter: &str,
    state: std::rc::Rc<js::state::Local>,
) -> Result<Value> {
    if matches!(stage, "publicAttach" | "publicReading" | "publicTarget") {
        use public_reading as public;
        let input: Value = serde_json::from_str(raw).map_err(|_| public::INVALID)?;
        if stage == "publicReading" {
            return public::view(&input);
        }
        let args: Value = serde_json::from_str(response).map_err(|_| public::INVALID)?;
        if stage == "publicAttach" {
            return Ok(json!({"profile":public::attach(&input,&args)?}));
        }
        let profile = public::Profile::parse(&input)?;
        let key = field(&args,"key");
        let link = if key.is_empty() {
            profile.check_read(url)?;
            url.to_owned()
        } else {
            let page = args["page"].as_u64().and_then(|n| u32::try_from(n).ok()).ok_or(public::INVALID)?;
            profile.search_url(key,page)?
        };
        return Ok(json!({"link":link}));
    }
    if matches!(stage, "request" | "loginCheck") {
        return js::request::run(stage, raw, url, response, None, state);
    }
    if matches!(stage, "reviewPlan" | "reviewPage") {
        return reviews::run(stage, raw, url, response)
            .map_err(|_| "评论与当前章节或书源规则不匹配");
    }
    if stage == "reviewFlags" {
        let rows: Vec<(String, Value)> = serde_json::from_str(raw).map_err(|_| INVALID)?;
        let mut pending = Vec::with_capacity(rows.len());
        let flags: Vec<_> = rows
            .into_iter()
            .map(|(base, rule)| {
                let (caps, rule) = reviews::capabilities(&base, rule);
                pending.push(review_rules::declared(&rule) & !caps);
                let mut names = Vec::new();
                if caps & review_rules::PARAGRAPH != 0 {
                    names.push("paragraphReview");
                }
                if caps & review_rules::CHAPTER != 0 {
                    names.push("chapterReview");
                }
                names
            })
            .collect();
        return Ok(json!({"flags": flags, "pending": pending}));
    }
    // A shelf repair reads only the already selected public book's metadata.
    // Do not run the imported source's request or detail scripts in this mode.
    if stage == "pageCover" {
        let expected: Value = serde_json::from_str(raw).map_err(|_| INVALID)?;
        let image = page_state::cover(response, url, field(&expected, "name"), field(&expected, "coverUrl"));
        return Ok(json!({"coverUrl": image.unwrap_or_default()}));
    }
    if stage == "bookLink" {
        return Ok(book_link::rank(raw, url, response).unwrap_or_else(|| json!({"url":""})));
    }
    let has_reading_context = stage == "contentPage";
    let has_book_context = matches!(stage, "infoPage" | "tocPage");
    let stage = match stage {
        "search" => Stage::Search,
        "info" | "infoPage" => Stage::Info,
        "toc" | "tocPage" => Stage::Toc,
        "content" | "contentPage" => Stage::Content,
        _ => return Err(INVALID),
    };
    let source: Value = serde_json::from_str(raw).map_err(|_| INVALID)?;
    // A keyword can yield a JSON list, while a pasted link, numeric ID or
    // single hit redirects to an HTML detail page. Match the final URL as
    // the Kindle reader does, without interpreting a response as a request.
    let direct = stage == Stage::Search
        && (!source["ruleBookInfo"].is_null() || !field(&source, "ruleBookName").is_empty())
        && book_link::search_is_detail(&source, url);
    let stage = if direct { Stage::Info } else { stage };
    let public = source.get(public_reading::PROFILE)
        .map(public_reading::Profile::parse).transpose()?;
    let adapted = public.as_ref().map(|p| p.page(url, response)).transpose()?.flatten();
    let response = adapted.as_deref().unwrap_or(response);
    let (rules, mut scripts) = stage.rules(source)?;
    scripts.state = state;
    if has_book_context { scripts.select_book(next_chapter)?; }
    if has_reading_context {
        scripts.reading = Some(serde_json::from_str(next_chapter).map_err(|_| INVALID)?);
    }
    if public.is_none() && stage == Stage::Content && page_state::locked(response, url) {
        return Err(page_state::PREVIEW);
    }
    let public_toc = stage == Stage::Toc && public.is_some() && adapted.is_some();
    let mut result = parse_page(stage, &rules, scripts, url, response, next_chapter, public_toc)?;
    if stage == Stage::Info {
        if let Some(thumbnail) = page_state::cover(response, url, field(&result, "name"), field(&result, "coverUrl")) {
            result["coverPlaceholder"] = result["coverUrl"].take();
            result["coverUrl"] = Value::String(thumbnail);
        }
    }
    if stage == Stage::Search && public.is_some() {
        let payload: Value = serde_json::from_str(response).map_err(|_| public_reading::EMPTY)?;
        result["hasMore"] = payload["data"]["has_more"].clone();
    }
    if !direct {
        return Ok(result);
    }
    if field(&result, "name").is_empty() {
        return Err("未匹配到图书详情，请检查书源");
    }
    result["bookUrl"] = Value::String(url.to_owned());
    Ok(json!({"items":[result], "hasMore":false}))
}

fn parse_page(
    stage: Stage,
    rules: &Value,
    scripts: Scripts,
    url: &str,
    response: &str,
    next_chapter: &str,
    public_toc: bool,
) -> Result<Value> {
    let mut ctx = Page {
        stage,
        public_toc,
        rules,
        url,
        patterns: Patterns::default(),
        scripts,
        rows: vec![],
        size: 0,
    };
    let init = field(rules, "init");
    let list = match stage {
        Stage::Search => field(rules, "bookList"),
        Stage::Toc => field(rules, "chapterList"),
        _ => "",
    };
    let list = list.strip_prefix(['-', '+']).unwrap_or(list).trim();
    if !field(rules, "webJs").is_empty() || !field(rules, "preUpdateJs").is_empty() {
        return Err(SCRIPT);
    }
    let body = response.trim_start_matches('\u{feff}');
    if stage == Stage::Content {
        let content = field(rules, "content");
        if content.is_empty() {
            return Err(INVALID);
        }
        let text = ctx.transform(content, body, true)?;
        // Pagination links and endnote definitions always come from the
        // original page, even when the chapter script returns a fragment.
        let next_rule = field(rules, "nextContentUrl");
        let next = ctx.scripts.reading.as_ref().map(|page| page.next.clone());
        let next = ctx.links(next_rule, body, None, Some(next.as_deref().unwrap_or(next_chapter)))?;
        let (text, mut marks) = chapter::render(text, body, url);
        let cleanup = field(rules, "replaceRegex");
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
        if let Some(hash) = web_font::detect(&rules["webFont"], body, url, trimmed)? {
            data["webFontHash"] = Value::String(hash);
        }
        attach_links(&mut data, next);
        return Ok(data);
    }
    if list.is_empty() && stage != Stage::Info {
        return Err(INVALID);
    }
    if list.len() > 65536 || init.len() > 65536 {
        return Err(LARGE);
    }
    let transformed;
    let (body, init) =
        if chapter_js_step(init).is_some() || split_field_replacement(init).1.is_some() {
            transformed = ctx.transform(init, body, false)?;
            (transformed.as_str(), "")
        } else {
            check(init)?;
            (body, init)
        };
    let selector = if stage == Stage::Info {
        [init, field(rules, "name"), field(rules, "tocUrl")]
            .into_iter()
            .find(|s| !s.is_empty())
            .unwrap_or_default()
    } else {
        list
    };
    let step = chapter_js_step(selector);
    let head = step.map_or(selector, |(head, _, _)| head);
    // Info can pick its parse mode from a name rule with @put; that rule
    // is checked after directive extraction by fields::select.
    if stage != Stage::Info { check(head)?; }
    if head.contains("{{") && stage != Stage::Info {
        return Err(SCRIPT);
    }
    let scripted = step.is_some() && stage != Stage::Info;
    let mode = detect_mode(head, body);
    if mode == ParseMode::Regex && !list.is_empty() {
        if scripted {
            return Err(SCRIPT);
        }
        for cap in regex_list(list)?.captures_iter(body) {
            ctx.push(Row::Captures(cap))?;
        }
        return ctx.finish(Row::Page(&html::parse_document(body), Some(body)), body);
    }
    if mode == ParseMode::JsonPath {
        let root: Value = serde_json::from_str(body).map_err(|_| BAD_JSON)?;
        let scope = if init.is_empty() {
            &root
        } else {
            jsonpath::select_elements(&root, init)
                .into_iter()
                .next()
                .unwrap_or(&root)
        };
        if scripted {
            ctx.scripted_list(list::Scope::Json(scope), list, body)?;
        } else if !list.is_empty() {
            // Avoid cloning an entire array on the common declarative path.
            for row in jsonpath::jsonpath_rows(scope, list) {
                ctx.push(Row::Json(&row))?;
            }
        }
        return ctx.finish(Row::Json(scope), body);
    }
    if mode == ParseMode::XPath {
        if scripted {
            return Err(SCRIPT);
        }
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
        return ctx.finish(Row::XPath(scope), body);
    }
    let mut doc = html::parse_document(body);
    if !init.is_empty() {
        doc = html::selected_document(&doc, init);
    }
    let doc = RowDocument::new(doc, body.len());
    if !list.is_empty() {
        ctx.scripted_list(list::Scope::Html(&doc), list, body)?;
    }
    // JS can match exact attribute order in an embedded JSON script.
    // Only serialize the DOM when a selector intentionally narrowed it.
    ctx.finish(Row::Page(&doc, init.is_empty().then_some(body)), body)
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

#[cfg(test)]
mod script_tests;

#[cfg(test)]
mod request_tests;

// A fresh, side-effect-free parser validates each boundary. Never hand a
// callback or a browser value to the rule's JavaScript interpreter.
fn web_authorization(raw: &str, link: &str, request: &str, lab: bool) -> anyhow::Result<Value> {
    use anyhow::{ensure, Context};
    let spec: Value = serde_json::from_str(raw)?;
    let input: Value = serde_json::from_str(request)?;
    ensure!(spec["enabledCookieJar"] != false);
    let plan = web_auth::Plan::new(
        spec["bookSourceUrl"].as_str().context("site")?,
        spec["loginUrl"].as_str().context("entry")?,
        &spec["loginWebAuth"],
        lab,
    )?;
    Ok(match input["action"].as_str() {
        Some("plan") => json!({"start":plan.start.as_str(),"providers":plan.providers,
            "callback":plan.callback.as_str(),"check":plan.check.as_str()}),
        Some("begin") => json!({"state":plan.begin(&url::Url::parse(link)?)?}),
        Some("callback") => {
            plan.returned(
                &url::Url::parse(link)?,
                input["state"].as_str().context("state")?,
            )?;
            json!({"valid":true})
        }
        Some("check") => {
            ensure!(link == plan.check.as_str());
            let valid = web_auth::status(input["status"].as_str().context("status")?.as_bytes());
            json!({"valid":valid})
        }
        _ => anyhow::bail!("invalid authorization action"),
    })
}
