// SPDX-License-Identifier: AGPL-3.0-only
//! Read-only ruleReview selectors adapted from Kindle's engine/source_reviews.rs.
//! The parser only receives text. The app fetches a planned URL without a session.
use super::review_rules::{self as rules, field, CHAPTER, PARAGRAPH};
use scraper::{ElementRef, Html, Selector};
use serde_json::{json, Value};
use std::{collections::BTreeMap, error::Error, sync::LazyLock};
use url::Url;
#[path = "jinjiang.rs"]
mod jinjiang;
type Result<T> = std::result::Result<T, Box<dyn Error>>;
struct Source {
    book_source_url: String,
    rule_review: Value,
    js_lib: Value,
}
#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct Query {
    chapter: String,
    book: String,
    page: u32,
    paragraph: u32,
    #[serde(default)]
    summary: bool,
    #[serde(default)]
    paragraph_data: String,
    #[serde(default)]
    body: String,
    #[serde(default)]
    url: String,
    #[serde(default)]
    followed: bool,
    counts: Option<BTreeMap<u32, u32>>,
    reply: Option<ReplyTarget>,
}

// Listing and reading must agree, including string-encoded ruleReview values.
pub(super) fn capabilities(base: &str, raw: Value) -> (u8, Value) {
    let rule = match raw {
        Value::String(s) => serde_json::from_str(&s).unwrap_or(Value::Null),
        value => value,
    };
    let flags = if jinjiang::supports(base) {
        PARAGRAPH | CHAPTER
    } else if rule.get("deviceOrigin").is_some() {
        0
    } else {
        rules::flags(base, &rule)
    };
    (flags, rule)
}

pub(super) fn run(stage: &str, raw: &str, query: &str, response: &str) -> Result<Value> {
    let (book_source_url, raw_rule, js_lib) = match serde_json::from_str::<(String,Value,Value)>(raw) {
        Ok(values) => values,
        Err(_) => { let (url, rule) = serde_json::from_str(raw)?; (url, rule, Value::Null) }
    };
    let (flags, rule_review) = capabilities(&book_source_url, raw_rule);
    let source = Source {
        book_source_url,
        rule_review,
        js_lib,
    };
    if query.is_empty() {
        return Ok(json!({"flags":flags}));
    }
    let q: Query = serde_json::from_str(query)?;
    if !rules::valid_reading_pair(&source.rule_review, &q.book, &q.chapter) {
        return Err("mismatched public book or chapter".into());
    }
    let need = if q.summary || q.paragraph > 0 {
        PARAGRAPH
    } else {
        CHAPTER
    };
    if flags & need == 0 || !(1..=100000).contains(&q.page) {
        return Err("unsupported review".into());
    }
    let page = (stage == "reviewPage").then_some(response);
    if jinjiang::supports(&source.book_source_url) {
        return jinjiang::read(&q, page);
    }
    if q.reply.as_ref().is_some_and(|r| r.thread.is_some()) {
        return Err("unexpected chapter thread".into());
    }
    if q.summary {
        if let Some(data) = page {
            return source.counts(data, &q);
        }
        return source.plan(field(&source.rule_review, "reviewSummaryUrl"), &q, 0, "");
    }
    source.list(&q, page)
}

fn number(value: &Value) -> Option<u32> {
    value
        .as_str()
        .and_then(|s| s.parse().ok())
        .or_else(|| value.as_u64()?.try_into().ok())
}
fn comment_body(element: ElementRef<'_>) -> String {
    body_text(element, false)
}

fn body_text(element: ElementRef<'_>, jinjiang: bool) -> String {
    let mut raw = String::new();
    for node in element.descendants().skip(1) {
        if let Some(text) = node.value().as_text() {
            if !node
                .parent()
                .and_then(ElementRef::wrap)
                .is_some_and(|parent| matches!(parent.value().name(), "script" | "style"))
            {
                raw.extend(
                    text.chars()
                        .filter(|c| !c.is_control() || c.is_whitespace()),
                );
            }
        } else if let Some(tag) = node.value().as_element() {
            if matches!(tag.name(), "br" | "p" | "div" | "li" | "blockquote") {
                raw.push('\n');
            } else if jinjiang && tag.name() == "img" {
                // Keep the text equivalent only. Never request an image from page markup.
                if let Some(name) = tag.attr("title").or_else(|| tag.attr("alt")) {
                    let name = name.trim().trim_matches(['[', ']']);
                    if !name.is_empty()
                        && name.chars().count() <= 20
                        && !name.contains(['[', ']'])
                        && !name.chars().any(char::is_control)
                    {
                        raw.push('[');
                        raw.push_str(name);
                        raw.push(']');
                    }
                }
            }
        }
    }
    // In JSON comments and replies, Jinjiang also sends HTML-escaped <br> tags.
    static ESCAPED_BREAK: LazyLock<regex::Regex> =
        LazyLock::new(|| regex::Regex::new(r"(?i)<br[ \t]*/?[ \t]*>").unwrap());

    let text = ESCAPED_BREAK.replace_all(&raw, "\n");
    text.lines()
        .map(|s| s.split_whitespace().collect::<Vec<_>>().join(" "))
        .filter(|s| !s.is_empty())
        .collect::<Vec<_>>()
        .join("\n")
}
#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct ReplyTarget {
    id: String,
    paragraph_data: String,
    thread: Option<jinjiang::Thread>,
}

fn valid_key(key: &str) -> bool {
    !key.trim().is_empty()
        && key.len() <= 512
        && !matches!(key, "." | "..")
        && !key.chars().any(char::is_control)
}

// Paragraph identifiers skip empty lines. Layout offsets are exclusive UTF-16
// positions in the unmodified Android chapter, including whitespace and CRLF.
fn paragraphs(body: &str, space: fn(char) -> bool) -> impl Iterator<Item = (usize, &str)> {
    let mut offset = 0;
    body.split_inclusive('\n').filter_map(move |line| {
        let trimmed = line.trim_end_matches(space);
        offset += trimmed.encode_utf16().count();
        let end = offset;
        offset += line[trimmed.len()..].encode_utf16().count();
        (!trimmed.is_empty()).then(|| (end, trimmed.trim_start_matches(space)))
    })
}

fn encoded(s: &str) -> String {
    urlencoding::encode(s).into_owned()
}

fn rows<'a>(data: &'a Value, path: &str) -> Result<Vec<&'a Value>> {
    let mut selected = if path.is_empty() {
        let mut root = data;
        for key in ["data", "items", "comments", "list"] {
            if let Some(child) = root.get(key) {
                root = child;
            }
        }
        vec![root]
    } else {
        jsonpath_lib::select(data, path)?
    };
    if let [Value::Array(items)] = selected.as_slice() {
        selected = items.iter().collect();
    }
    Ok(selected)
}

fn string(row: &Value, selector: &str) -> String {
    if selector.is_empty() {
        return String::new();
    }
    let Ok(values) = jsonpath_lib::select(row, selector) else {
        return String::new();
    };
    match values.first() {
        Some(Value::String(s)) => s.trim().to_owned(),
        Some(Value::Number(n)) => n.to_string(),
        _ => String::new(),
    }
}

fn css(s: &str) -> Result<Selector> {
    Selector::parse(s.strip_prefix("@css:").ok_or("expected CSS")?)
        .map_err(|_| "invalid review selector".into())
}
fn html_value(row: ElementRef<'_>, key: &str) -> Result<String> {
    if key.is_empty() {
        return Ok(String::new());
    }
    if !key.starts_with("@css:") {
        return Err("expected CSS field".into());
    }
    let (selector, attr) = key[5..]
        .rsplit_once('@')
        .map_or((key, "text"), |(s, a)| (&key[..5 + s.len()], a));
    let element = if selector == "@css::scope" {
        Some(row)
    } else {
        row.select(&css(selector)?).next()
    };
    let Some(element) = element else {
        return Ok(String::new());
    };
    Ok(match attr {
        "text" | "html" | "textNodes" => comment_body(element),
        a => element.attr(a).unwrap_or("").to_owned(),
    })
}

#[derive(Clone, Copy)]
struct Fields<'a> {
    author: &'a str,
    body: &'a str,
    time: &'a str,
}

impl<'a> Fields<'a> {
    fn replies(self, rule: &'a Value) -> Self {
        let inherit = |key, default| match field(rule, key) {
            "" => default,
            value => value,
        };
        Self {
            author: inherit("replyNameRule", self.author),
            body: inherit("replyContentRule", self.body),
            time: inherit("replyTimeRule", self.time),
        }
    }

    fn json(self, row: &Value) -> Option<Value> {
        comment(
            string(row, self.author),
            string(row, self.body),
            string(row, self.time),
        )
    }

    fn html(self, row: ElementRef<'_>) -> Result<Option<Value>> {
        Ok(comment(
            html_value(row, self.author)?,
            html_value(row, self.body)?,
            html_value(row, self.time)?,
        ))
    }
}

struct ReplyRule<'a> {
    id: &'a str,
    count: &'a str,
    template: &'a str,
    fields: Fields<'a>,
}

impl<'a> ReplyRule<'a> {
    fn new(source: &'a Source, para: bool, parent: Fields<'a>, html: bool) -> Option<Self> {
        let rule = &source.rule_review;
        let template = field(rule, "reviewQuoteUrl");
        rules::reply_url(&source.book_source_url, template, para, "1")?;
        let id = if !para && !field(rule, "reviewIdRule").is_empty() {
            field(rule, "reviewIdRule")
        } else {
            field(rule, "detailIdRule")
        };
        let count = field(rule, "replyCountRule");
        let reply_html = field(rule, "replyListRule").starts_with("@css:");
        let fields = if reply_html == html {
            parent
        } else {
            Fields {
                author: "",
                body: "",
                time: "",
            }
        }
        .replies(rule);
        (rules::selector(id, html, false)
            && rules::selector(count, html, false)
            && rules::reply_selectors(rule, reply_html)
            && rules::selector(fields.body, reply_html, false))
        .then_some(Self {
            id,
            count,
            template,
            fields,
        })
    }

    fn attach(&self, item: &mut Value, id: String, count: String, paragraph_data: &str) {
        let Ok(total) = count.trim().parse::<u32>() else {
            return;
        };
        // Prefer the local snapshot when it already contains every reply.
        if total <= number(&item["replies"]).unwrap_or(0)
            || !valid_key(&id)
            || !valid_key(paragraph_data)
        {
            return;
        }
        item.as_object_mut().unwrap().remove("inlineReplies");
        item["replies"] = total.into();
        item["replyTo"] = json!({"id": id, "paragraphData": paragraph_data});
    }
}

fn comment(author: String, body: String, time: String) -> Option<Value> {
    let body = body.trim();
    (!body.is_empty()).then(|| {
        json!({
            "author":author.chars().take(48).collect::<String>(), "body":body,
            "time":time.chars().take(32).collect::<String>(), "bodyTruncated":false, "replies":0
        })
    })
}

// Keep replies with their parent in the same snapshot. A later click must
// not refetch an edited page and accidentally show another reader's thread.
fn attach_replies(
    parent: &mut Value,
    children: impl Iterator<Item = Result<Option<Value>>>,
    budget: &mut usize,
) -> Result<()> {
    let mut replies = Vec::new();
    for row in children {
        if let Some(reply) = row? {
            *budget = budget
                .checked_sub(serde_json::to_vec(&reply)?.len())
                .ok_or("too many replies")?;
            replies.push(reply);
        }
    }
    if !replies.is_empty() {
        parent["replies"] = replies.len().into();
        parent["inlineReplies"] = Value::Array(replies);
    }
    Ok(())
}

impl Source {
    fn plan(&self, template: &str, q: &Query, index: usize, data: &str) -> Result<Value> {
        let chapter = &q.chapter;
        let book = &q.book;
        let page = q.page;
        let context = rules::ReviewPage { book, chapter, library: self.js_lib.as_str().unwrap_or("") };
        if let Some(query) = context.endpoint(&self.book_source_url, template, index, data, page)? {
            let mut plan = json!({"url":query.url.as_str(), "publicOrigin":self.book_source_url});
            if let Some(body) = query.json { plan["queryJson"] = Value::String(body); }
            return Ok(plan);
        }
        let full =
            template.starts_with("{{chapterUrl}}") || template.starts_with("{{chapter.url}}");
        let chapter_value = if full {
            chapter.to_owned()
        } else {
            encoded(chapter)
        };
        let vars = [
            ("{{chapterUrl}}", chapter_value.clone()),
            ("{{chapter.url}}", chapter_value),
            ("{{bookUrl}}", encoded(book)),
            ("{{bookId}}", encoded(&rules::resource_id(book, "bookId"))),
            ("{{chapterId}}", encoded(&rules::resource_id(chapter, "chapterId"))),
            ("{{page}}", page.to_string()),
            ("{{offset}}", rules::offset(&self.rule_review, template, q.reply.is_some(), page)),
            ("{{paraIndex}}", index.to_string()),
            ("{{paragraphId}}", encoded(data)),
            ("{{paraData}}", encoded(data)),
        ];
        let url =
            rules::resolve(&self.book_source_url, template, &vars).ok_or("invalid review URL")?;

        // IDs originating in a response may never pick the host of a request.
        if !data.is_empty() {
            let mut probe = vars.clone();
            for (name, value) in &mut probe {
                if matches!(*name, "{{paraData}}" | "{{paragraphId}}") {
                    *value = "1".to_owned();
                }
            }
            if rules::resolve(&self.book_source_url, template, &probe)
                .ok_or("invalid URL")?
                .origin()
                != url.origin()
            {
                return Err("unsafe origin".into());
            }
        }
        let mut plan = json!({"url":url.as_str()});
        if self.rule_review.get("publicReadingSite").is_some() {
            plan["publicReading"] = Value::Bool(true);
        }
        Ok(plan)
    }
    fn origin(&self) -> usize {
        if self.rule_review["indexBase"] == 0 {
            0
        } else {
            1
        }
    }

    fn counts(&self, raw: &str, q: &Query) -> Result<Value> {
        let body = q.body.as_str();
        let r = &self.rule_review;
        let json = rules::response(raw.as_bytes())?;
        let lines = field(r, "summaryParagraphsRule");
        if !lines.is_empty() {
            let parts = rows(&json, lines)?;
            let mut local = body.lines().map(str::trim).filter(|l| !l.is_empty());
            for part in parts {
                let line = part.as_str().ok_or("invalid paragraph text")?.trim();
                if line.is_empty() {
                    continue;
                }
                if !local.next().is_some_and(|s| {
                    s.chars()
                        .filter(|c| !c.is_whitespace())
                        .eq(line.chars().filter(|c| !c.is_whitespace()))
                }) {
                    return Err("paragraph mismatch".into());
                }
            }
            if local.next().is_some() {
                return Err("paragraph count mismatch".into());
            }
        }
        let computed = rules::ReviewPage { book: &q.book, chapter: &q.chapter, library: self.js_lib.as_str().unwrap_or("") }.summary(r, &json)?;
        let mut result = BTreeMap::new();
        let mut add = |key: &str, count: &str, data: String| {
            if let (Ok(n), Ok(c)) = (key.parse::<usize>(), count.parse::<u32>()) {
                if n >= self.origin() && n < 2_097_152 && c > 0 {
                    result.insert(
                        n - self.origin() + 1,
                        (
                            if data.is_empty() {
                                key.to_string()
                            } else {
                                data
                            },
                            c,
                        ),
                    );
                }
            }
        };
        if let Some(rows) = computed {
            for [key,count,data] in rows { add(&key,&count,data); }
        } else if r["summaryMap"] == true {
            let selected = rows(&json, field(r,"summaryListRule"))?;
            let map = selected
                .first()
                .and_then(|v| v.as_object())
                .ok_or("invalid paragraph counts")?;
            for (k, v) in map {
                let (count, data) = rules::map_entry(r, v, string);
                add(k, &count, data);
            }
        } else {
            for row in rows(&json, field(r, "summaryListRule"))? {
                add(
                    &string(row, field(r, "summaryParagraphIndexRule")),
                    &string(row, field(r, "summaryCountRule")),
                    string(row, field(r, "summaryParagraphDataRule")),
                );
            }
        }

        let marks: Vec<_> = paragraphs(body, char::is_whitespace)
            .enumerate()
            .filter_map(|(i, (end, s))| {
                let (data, count) = result.get(&(i + 1))?;
                if !valid_key(data) {
                    return None;
                }
                let excerpt = s.chars().take(64).collect::<String>();
                Some(json!({"paragraph":i+1,"data":data,"count":count,"text":excerpt,"end":end}))
            })
            .take(512)
            .collect();
        Ok(json!({"marks":marks}))
    }

    fn list(&self, q: &Query, response: Option<&str>) -> Result<Value> {
        let paragraph = q.paragraph;
        let page = q.page;
        let reply_to = &q.reply;
        let para = paragraph != 0;
        let r = &self.rule_review;
        let (parent_url, list, author, body, time) = if para {
            (
                rules::detail_url(r),
                "detailListRule",
                "detailNameRule",
                "detailContentRule",
                "detailTimeRule",
            )
        } else {
            (
                rules::chapter_url(r),
                "reviewList",
                "authorRule",
                "contentRule",
                "postTimeRule",
            )
        };
        let index = if para {
            paragraph as usize - 1 + self.origin()
        } else {
            0
        };
        let parent = Fields {
            author: field(r, author),
            body: field(r, body),
            time: field(r, time),
        };
        let selector = field(r, list);
        let remote = ReplyRule::new(self, para, parent, selector.starts_with("@css:"));
        let is_reply = reply_to.is_some();
        let key = if let Some(target) = reply_to {
            if !valid_key(&target.id) || !valid_key(&target.paragraph_data) {
                return Err("invalid reply identifier".into());
            }
            target.paragraph_data.clone()
        } else if para && !q.paragraph_data.is_empty() {
            if !valid_key(&q.paragraph_data) {
                return Err("invalid paragraph".into());
            }
            q.paragraph_data.clone()
        } else {
            index.to_string()
        };
        let reply_url;
        let (template, selector, fields) = if let Some(target) = reply_to {
            let spec = remote.as_ref().ok_or("missing reply rule")?;
            reply_url = rules::reply_url(
                &self.book_source_url,
                spec.template,
                para,
                &encoded(&target.id),
            )
            .ok_or("invalid reply template")?;
            (reply_url.as_str(), field(r, "replyListRule"), spec.fields)
        } else {
            (parent_url, selector, parent)
        };
        let by_page = rules::paged(template);

        let Some(raw) = response else {
            return self.plan(template, q, index, &key);
        };
        let link = field(r, "reviewLinkRule");
        if !q.followed && !para && !is_reply && !link.is_empty() {
            let url = Url::parse(&q.url)?;
            let doc = Html::parse_document(raw);
            let href = html_value(doc.root_element(), link)?;
            if !href.is_empty() {
                let target = url.join(&href)?;
                if target.origin() != url.origin()
                    || !target.username().is_empty()
                    || target.password().is_some()
                {
                    return Err("invalid review link".into());
                }
                if target != url {
                    return Ok(json!({"url":target.as_str()}));
                }
            }
        }
        let per_page = rules::page_size(r, template, is_reply);
        let mut paging = (None, None);
        let limit = per_page;
        let skip = (page as usize - 1) * per_page;
        let start = if by_page { 0 } else { skip };
        let mut items = Vec::new();
        let reply = parent.replies(r);
        let reply_list = field(r, "replyListRule");
        let html = selector.starts_with("@css:");
        // "$" selects an entire reply response, but would repeat the parent
        // itself if interpreted as an embedded preview.
        let threaded = !is_reply && reply_list != "$" && rules::reply_selectors(r, html);
        let metadata = remote.as_ref().filter(|_| !is_reply);

        let mut inline_size = 2 * 1024 * 1024;
        let count;
        if html {
            let doc = Html::parse_document(raw);
            let children = threaded.then(|| css(reply_list)).transpose()?;
            let css = css(selector)?;
            let all: Vec<_> = doc.select(&css).collect();
            count = all.len();
            for row in all.into_iter().skip(start).take(limit) {
                if let Some(mut item) = fields.html(row)? {
                    if let Some(path) = &children {
                        attach_replies(
                            &mut item,
                            row.select(path).map(|v| reply.html(v)),
                            &mut inline_size,
                        )?;
                    }
                    if let Some(spec) = metadata {
                        spec.attach(
                            &mut item,
                            html_value(row, spec.id)?,
                            html_value(row, spec.count)?,
                            &key,
                        );
                    }
                    items.push(item);
                }
            }
        } else {
            let root = rules::response(raw.as_bytes())?;
            if para && !is_reply && by_page {
                paging = rules::detail_paging(r, &root)?;
            }
            let mut all = rows(&root, selector)?;
            if !is_reply && para && r["detailMap"] == true {
                all = all
                    .first()
                    .and_then(|v| v.get(&key))
                    .and_then(Value::as_array)
                    .map(|items| items.iter().collect())
                    .unwrap_or_default();
            }
            count = all.len();
            let visible = &all[start.min(count)..start.saturating_add(limit).min(count)];
            let bodies = rules::ReviewPage { book: &q.book, chapter: &q.chapter, library: self.js_lib.as_str().unwrap_or("") }.bodies(fields.body, visible)?;
            for (i, row) in visible.iter().copied().enumerate() {
                let parsed = match &bodies {
                    Some(text) => comment(string(row, fields.author), text[i].clone(), string(row, fields.time)),
                    None => fields.json(row),
                };
                if let Some(mut item) = parsed {
                    if threaded {
                        let children = rows(row, reply_list)?;
                        attach_replies(
                            &mut item,
                            children.into_iter().map(|v| Ok(reply.json(v))),
                            &mut inline_size,
                        )?;
                    }
                    if let Some(spec) = metadata {
                        spec.attach(
                            &mut item,
                            string(row, spec.id),
                            string(row, spec.count),
                            &key,
                        );
                    }
                    items.push(item);
                }
            }
        }
        if count > start && items.is_empty() {
            return Err("review body did not match".into());
        }

        let (flag, total) = paging;
        let more = if by_page {
            count > 0 && flag.unwrap_or_else(|| total.map_or(count >= per_page, |n| skip + count < n as usize))
        } else {
            count > skip + per_page
        };
        Ok(json!({"items":items,"more":more,"batchSize":per_page,
            "total":if by_page {total.map(|n| n as usize)} else {Some(count)}}))
    }
}
