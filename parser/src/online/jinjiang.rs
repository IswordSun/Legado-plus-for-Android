// SPDX-License-Identifier: AGPL-3.0-only
//! Public Jinjiang reviews. Same links and paragraph alignment as Kindle's
//! engine/reviews.rs. Build every endpoint from numeric IDs, never page links.
use super::{
    attach_replies, body_text, comment, css, json, number, BTreeMap, ElementRef, Html, Query,
    Result, Url, Value,
};
const SITE: &str = "https://www.jjwxc.net";
const API: &str = "https://www.jjwxc.net/app.jjwxc/Pc/comment";

// The chapter page already carries the first batch. Count the *server* rows,
// before dropping empty/duplicate replies, to avoid repeating them on page two.
#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(super) struct Thread {
    book: u32,
    chapter: u32,
    source_page: u32,
    initial: u32,
    limit: u32,
    total: u32,
}

fn chapter_url(book: u32, chapter: u32, page: u32) -> String {
    format!("{SITE}/comment.php?novelid={book}&chapterid={chapter}&page={page}")
}

pub(super) fn supports(base: &str) -> bool {
    Url::parse(base).is_ok_and(|u| {
        matches!(u.scheme(), "http" | "https")
            && u.port().is_none()
            && u.username().is_empty()
            && u.password().is_none()
            && matches!(u.host_str(), Some("m.jjwxc.net" | "www.jjwxc.net"))
    })
}

fn id(s: &str) -> Result<u32> {
    s.parse::<u32>()
        .ok()
        .filter(|n| *n > 0)
        .ok_or_else(|| "invalid review id".into())
}

fn link(s: &str) -> Result<(u32, Option<u32>)> {
    if !supports(s) {
        return Err("unexpected host".into());
    }
    let url = Url::parse(s)?;
    match (url.host_str(), url.path()) {
        (Some("m.jjwxc.net"), path) => {
            let mut parts = path.trim_end_matches('/').split('/');
            if parts.next() != Some("") || parts.next() != Some("book2") {
                return Err("invalid path".into());
            }
            let book = id(parts.next().ok_or("no book")?)?;
            let chapter = parts.next().map(id).transpose()?;
            if parts.next().is_some() {
                return Err("extra path".into());
            }
            Ok((book, chapter))
        }
        (Some("www.jjwxc.net"), "/onebook.php") => {
            let (mut book, mut chapter) = (None, None);
            for (k, v) in url.query_pairs() {
                let key = match k.as_ref() {
                    "novelid" => &mut book,
                    "chapterid" => &mut chapter,
                    _ => continue,
                };
                if key.replace(id(&v)?).is_some() {
                    return Err("ambiguous review id".into());
                }
            }
            Ok((book.ok_or("missing novel")?, chapter))
        }
        _ => Err("invalid chapter".into()),
    }
}

fn data(raw: &str) -> Result<Value> {
    let mut reply: Value = serde_json::from_str(raw)?;
    if number(&reply["code"]) != Some(200) {
        return Err("review request rejected".into());
    }
    Ok(reply["data"].take())
}

pub(super) fn read(q: &Query, page: Option<&str>) -> Result<Value> {
    let (book, part) = link(&q.chapter)?;
    let chapter = part.ok_or("missing chapter")?;
    if link(&q.book)?.0 != book {
        return Err("unrelated chapter".into());
    }
    if let Some(reply) = &q.reply {
        if let Some(thread) = &reply.thread {
            if q.summary
                || q.paragraph != 0
                || !reply.paragraph_data.is_empty()
                || (book, chapter) != (thread.book, thread.chapter)
            {
                return Err("unrelated chapter thread".into());
            }
            return thread.read(id(&reply.id)?, q.page, page);
        }
        if q.summary || q.paragraph == 0 {
            return Err("missing chapter thread".into());
        }
    }
    let referer = format!("{SITE}/onebook.php?novelid={book}&chapterid={chapter}");
    let plan = |url: String, legacy: bool| json!({"url":url,"referer":referer,"legacyHtml":legacy});
    if q.summary {
        if let Some(counts) = &q.counts {
            if !q.followed {
                return Err("invalid summary step".into());
            }
            return align(&q.body, page.ok_or("missing original text")?, counts);
        }
        let Some(raw) = page else {
            return Ok(plan(
                format!("{API}/getNovelParagraphCommentNum?novelid={book}&chapterid={chapter}"),
                false,
            ));
        };
        let stats = data(raw)?;
        let counts: BTreeMap<_, _> = stats
            .as_array()
            .ok_or("invalid counts")?
            .iter()
            .filter_map(|row| {
                let n = number(&row["paragraph_id"])?;
                let count = number(&row["comment_total"])?;
                (n > 0 && count > 0).then_some((n, count))
            })
            .collect();
        if counts.is_empty() {
            return Ok(json!({"marks":[]}));
        }
        let mut next = plan(referer.clone(), true);
        next["counts"] = json!(counts);
        return Ok(next);
    }
    if q.paragraph == 0 {
        let url = chapter_url(book, chapter, q.page);
        return match page {
            Some(html) => chapter_page(html, book, chapter, &url, q.page),
            None => Ok(plan(url, true)),
        };
    }
    let limit = if q.reply.is_some() { 10 } else { 20 };
    let offset = (q.page - 1) * limit;
    if let Some(raw) = page {
        return paragraph_page(q, &data(raw)?, offset, limit);
    }
    let url = if let Some(reply) = &q.reply {
        if id(&reply.paragraph_data)? != q.paragraph {
            return Err("wrong paragraph".into());
        }
        let comment = id(&reply.id)?;
        format!("{API}/getReplyList?novelid={book}&chapterid={chapter}&commentid={comment}&offset={offset}&limit={limit}&formatter=app")
    } else {
        format!("{API}/getCommentList?novelId={book}&chapterId={chapter}&paragraph_id={}&offset={offset}&limit={limit}",q.paragraph)
    };
    Ok(plan(url, false))
}

fn space(c: char) -> bool {
    c.is_whitespace() || matches!(c, '\u{200b}' | '\u{feff}')
}

// Page breaks, indentation and blank lines must not change review IDs.
// A stale local chapter must never display a comment against different text.
fn align(body: &str, html: &str, counts: &BTreeMap<u32, u32>) -> Result<Value> {
    let doc = Html::parse_document(html);
    let content = doc
        .select(&css("@css:#paragraph_comment_content")?)
        .next()
        .ok_or("missing paragraphs")?;
    let mut web = String::new();
    let mut lines = super::paragraphs(body, space).enumerate();
    let mut marks = Vec::new();
    let mut finish = |web: &mut String| -> Result<()> {
        if web.is_empty() {
            return Ok(());
        }
        let (index, (end, line)) = lines.next().ok_or("extra paragraph")?;
        if !line.chars().filter(|&c| !space(c)).eq(web.chars()) {
            return Err("paragraph mismatch".into());
        }
        let n = index as u32 + 1;
        if let Some(count) = counts.get(&n).filter(|_| marks.len() < 512) {
            let excerpt = line.chars().take(64).collect::<String>();
            marks.push(
                json!({"paragraph":n,"data":n.to_string(),"count":count,"text":excerpt,"end":end}),
            );
        }
        web.clear();
        Ok(())
    };
    for node in content.children() {
        if let Some(s) = node.value().as_text() {
            web.extend(s.chars().filter(|&c| !space(c)));
        } else if let Some(el) = ElementRef::wrap(node) {
            if el.value().name() == "br" {
                finish(&mut web)?
            } else {
                for s in el.text() {
                    web.extend(s.chars().filter(|&c| !space(c)));
                }
            }
        }
    }
    finish(&mut web)?;
    if lines.next().is_some() {
        return Err("missing paragraph".into());
    }
    Ok(json!({"marks":marks}))
}

fn paragraph_page(q: &Query, data: &Value, offset: u32, limit: u32) -> Result<Value> {
    let replies = q.reply.is_some();
    let (list, body, author, date) = if replies {
        (
            data.as_array().or_else(|| data["replyList"].as_array()),
            "replyBody",
            "replyAuthor",
            "replyDate",
        )
    } else {
        (
            data["commentList"].as_array(),
            "commentBody",
            "commentAuthor",
            "commentDate",
        )
    };
    let rows = list.ok_or("missing comments")?;
    let mut items = Vec::new();
    for row in rows.iter().take(limit as usize) {
        if !replies && number(&row["paragraph_id"]) != Some(q.paragraph) {
            continue;
        }
        let html = Html::parse_fragment(row[body].as_str().unwrap_or(""));
        let mut text = body_text(html.root_element(), true);
        if text.is_empty() && replies {
            text = "（这条回复没有可显示的文字）".into();
        }
        let Some(mut item) = comment(
            row[author].as_str().unwrap_or("").to_owned(),
            text,
            row[date].as_str().unwrap_or("").to_owned(),
        ) else {
            continue;
        };
        if !replies {
            if let (Some(id), Some(count)) = (
                number(&row["commentId"]).filter(|n| *n > 0),
                number(&row["replyTotal"]).filter(|n| *n > 0),
            ) {
                item["replies"] = count.into();
                item["replyTo"] =
                    json!({"id":id.to_string(),"paragraphData":q.paragraph.to_string()});
            }
        }
        items.push(item);
    }
    let more = if replies {
        rows.len() >= limit as usize
    } else {
        offset + (rows.len() as u32) < number(&data["commentTotal"]).unwrap_or(0)
    };
    Ok(json!({"items":items,"more":more,"jinjiang":true}))
}

impl Thread {
    fn read(&self, parent: u32, page: u32, raw: Option<&str>) -> Result<Value> {
        if !(1..=100000).contains(&self.source_page)
            || !(1..=100).contains(&self.initial)
            || !(1..=100).contains(&self.limit)
            || !(2..=100000).contains(&page)
        {
            return Err("invalid chapter reply page".into());
        }
        let offset = self.initial + (page - 2) * self.limit;
        if offset >= self.total {
            return Err("end of chapter replies".into());
        }
        let (book, chapter, limit) = (self.book, self.chapter, self.limit);
        let Some(raw) = raw else {
            let url = format!("{SITE}/app.jjwxc/Pc/Comment/getCommentAndReplyList?novelid={book}&chapterid={chapter}&commentid={parent}&offset={offset}&limit={limit}");
            return Ok(json!({"url":url,"referer":chapter_url(book,chapter,self.source_page)}));
        };
        let response = data(raw)?;
        let rows = response["reply_list"]
            .as_array()
            .ok_or("missing chapter replies")?;
        if rows.len() > limit as usize {
            return Err("invalid chapter reply count".into());
        }
        let items = chapter_replies(rows, book, chapter, parent);
        if !rows.is_empty() && items.is_empty() {
            return Err("mismatched chapter replies".into());
        }
        let more = !items.is_empty() && offset + limit < self.total;
        Ok(json!({"items":items,"more":more,"jinjiang":true}))
    }
}

// Only deserialize the array and read the scalar fields. Never execute page code.
fn embedded(script: &str, parent: u32) -> Option<(Vec<Value>, u32)> {
    let args = script
        .trim()
        .strip_prefix("document.write(showReplyList(")?
        .trim_start();
    let mut stream = serde_json::Deserializer::from_str(args).into_iter::<Vec<Value>>();
    let rows = stream.next()?.ok()?;
    let mut tail = args[stream.byte_offset()..]
        .split(',')
        .skip(1)
        .map(|s| s.trim().trim_matches('\''));
    if tail.next()? != format!("reply_{parent}") {
        return None;
    }
    let total = tail.next()?.parse().ok()?;
    if tail.next()? != "0" || rows.len() > 100 {
        return None;
    }
    Some((rows, total))
}

fn chapter_replies(rows: &[Value], book: u32, chapter: u32, parent: u32) -> Vec<Value> {
    let mut seen = std::collections::HashSet::new();
    rows.iter()
        .filter_map(|r| {
            if number(&r["novelid"])? != book
                || number(&r["chapterid"])? != chapter
                || number(&r["commentid"])? != parent
                || !seen.insert(number(&r["replyid"])?)
            {
                return None;
            }
            let html = Html::parse_fragment(r["commentbody"].as_str()?);
            let name = r["foldlingreplyauthor"]
                .as_str()
                .filter(|s| !s.is_empty())
                .or_else(|| r["commentauthor"].as_str())
                .unwrap_or_default();
            comment(
                name.to_owned(),
                body_text(html.root_element(), true),
                r["commentdate"].as_str().unwrap_or_default().to_owned(),
            )
        })
        .collect()
}

fn chapter_page(html: &str, book: u32, chapter: u32, url: &str, page: u32) -> Result<Value> {
    let doc = Html::parse_document(html);
    let root = doc
        .select(&css(&format!("@css:#comments_{book}"))?)
        .next()
        .ok_or("missing chapter comments")?;
    let body = css("@css:.readbody")?;
    let author = css("@css:.redcommentreaderid")?;
    let bar = css("@css:.tdtitle")?;
    let scripts = css("@css:.replycontent > script")?;
    let limit = doc
        .select(&css("@css:#comment_default_reply_limit")?)
        .next()
        .and_then(|v| v.attr("data-limit")?.parse::<u32>().ok())
        .filter(|n| (1..=100).contains(n))
        .unwrap_or(20);
    let mut budget = 2 * 1024 * 1024;
    let date = regex::Regex::new(r"\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}")?;
    let items: Vec<_> = root
        .select(&css("@css::scope > div[data-commentid]")?)
        .take(100)
        .filter_map(|row| {
            let body = body_text(row.select(&body).next()?, true);
            let name = row
                .select(&author)
                .next()
                .map(|v| v.text().collect::<String>())
                .unwrap_or_default();
            let meta = row
                .select(&bar)
                .next()
                .map(|v| v.text().collect::<String>())
                .unwrap_or_default();
            let time = date
                .find(&meta)
                .map(|m| m.as_str().to_owned())
                .unwrap_or_default();
            let mut item = comment(name.trim().to_owned(), body, time)?;
            if let Some(parent) = row.attr("data-commentid").and_then(|s| id(s).ok()) {
                if let Some((rows, total)) = row
                    .select(&scripts)
                    .find_map(|script| embedded(&script.text().collect::<String>(), parent))
                {
                    let initial = rows.len() as u32;
                    let replies = chapter_replies(&rows, book, chapter, parent);
                    let loaded = replies.len();
                    if attach_replies(
                        &mut item,
                        replies.into_iter().map(|v| Ok(Some(v))),
                        &mut budget,
                    )
                    .is_ok()
                        && loaded > 0
                        && initial < total
                    {
                        item["replies"] = total.into();
                        item["more"] = true.into();
                        item["replyTo"] = json!({"id":parent.to_string(),"paragraphData":"",
                            "thread":{"book":book,"chapter":chapter,"sourcePage":page,
                                      "initial":initial,"limit":limit,"total":total}});
                    }
                }
            }
            Some(item)
        })
        .collect();
    let current = Url::parse(url)?;
    let more = doc
        .select(&css("@css:a[href*='page=']")?)
        .filter_map(|a| current.join(a.attr("href")?).ok())
        .any(|u| {
            u.origin() == current.origin()
                && u.path() == current.path()
                && current
                    .query_pairs()
                    .filter(|(k, _)| k != "page")
                    .all(|p| u.query_pairs().any(|v| p == v))
                && u.query_pairs()
                    .any(|(k, v)| k == "page" && v.parse::<u32>().ok() == Some(page + 1))
        });
    Ok(json!({"items":items,"more":more,"jinjiang":true}))
}
