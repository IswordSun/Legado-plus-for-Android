// SPDX-License-Identifier: AGPL-3.0-only
//! Rank sources for a shared book URL in one parser call. This stage never
//! fetches the URL or evaluates a source's request options or templates.
use regex::{Regex, RegexBuilder};
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::LazyLock;
use url::Url;

const LINK_LIMIT: usize = 4095;
static WEB: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)https?://").unwrap());

#[derive(Deserialize)]
struct Rule {
    site: String,
    #[serde(default)]
    search: String,
    #[serde(default)]
    pattern: String,
}

// The WHATWG parser accepts forms such as https:///host, https:host,
// https://@host and backslashes. Reject them before normalization.
fn web_url(raw: &str) -> Option<Url> {
    if raw.len() > LINK_LIMIT
        || raw.contains(['\\', '{', '}'])
        || raw.chars().any(|c| c.is_control() || c.is_whitespace())
    {
        return None;
    }
    let (scheme, rest) = raw.split_once("://")?;
    if !scheme.eq_ignore_ascii_case("https") && !scheme.eq_ignore_ascii_case("http") {
        return None;
    }
    let authority = rest.split(['/', '?', '#']).next()?;
    if authority.is_empty() || authority.contains('@') {
        return None;
    }
    let mut url = Url::parse(raw).ok()?;
    if !matches!(url.scheme(), "http" | "https")
        || !url.has_host()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.port() == Some(0)
    {
        return None;
    }
    url.set_fragment(None);
    (url.as_str().len() <= LINK_LIMIT).then_some(url)
}

fn pasted_url(text: &str) -> Option<Url> {
    if text.len() > LINK_LIMIT || text.contains(['{', '}', '\0']) {
        return None;
    }
    let lower = text.to_ascii_lowercase();
    if ["javascript:", "@js:", "@webjs:", "<js>", "<script"]
        .iter()
        .any(|marker| lower.contains(marker))
    {
        return None;
    }
    WEB.find_iter(text).find_map(|start| {
        let before = &text[..start.start()];
        // Do not extract an inner link from e.g. intent://...?...=https://...
        // or from the middle of another malformed URL.
        let prev = before.chars().next_back();
        if prev.is_some_and(|c| {
            c.is_ascii() && !c.is_whitespace() && !matches!(c, '(' | '[' | '<' | '"' | '\'' | ':')
        }) {
            return None;
        }
        if let Some(label) = before.strip_suffix(':') {
            if label.ends_with(|c: char| c.is_ascii_alphanumeric()) {
                return None;
            }
        }
        let rest = &text[start.start()..];
        let end = rest
            .find(|c: char| {
                c.is_whitespace()
                    || matches!(
                        c,
                        '<' | '>'
                            | '"'
                            | '“'
                            | '”'
                            | '《'
                            | '》'
                            | '「'
                            | '」'
                            | '【'
                            | '】'
                            | '，'
                            | '。'
                            | '；'
                            | '！'
                            | '）'
                    )
            })
            .unwrap_or(rest.len());
        let candidate = rest[..end].trim_end_matches([',', ';', '.']);
        let close = match prev {
            Some('(') => ')',
            Some('[') => ']',
            Some('\'') => '\'',
            _ => return web_url(candidate),
        };
        web_url(candidate.strip_suffix(close).unwrap_or(candidate))
    })
}

fn site_host(host: &str) -> &str {
    ["www.", "m.", "mobile."]
        .into_iter()
        .find_map(|prefix| host.strip_prefix(prefix))
        .unwrap_or(host)
}

fn affinity(raw: &str, target: &Url) -> u8 {
    // A search template can contain {{key}}, spaces, or POST options in
    // the path or query. Only its literal origin contributes to the score.
    let Some((scheme, rest)) = raw.trim().split_once("://") else {
        return 0;
    };
    let authority = rest.split(['/', '?', '#', ',']).next().unwrap_or_default();
    let Some(site) = web_url(&format!("{scheme}://{authority}")) else {
        return 0;
    };
    if site.port() != target.port() {
        return 0;
    }
    match (site.host_str(), target.host_str()) {
        (Some(a), Some(b)) if a == b => 2,
        (Some(a), Some(b)) if site_host(a) == site_host(b) => 1,
        _ => 0,
    }
}

fn whole_pattern(pattern: &str) -> Option<Regex> {
    if pattern.is_empty() || pattern.len() > LINK_LIMIT {
        return None;
    }
    // Use the linear regex engine, never the Java compatibility backtracker.
    RegexBuilder::new(&format!(r"\A(?:{pattern})\z"))
        .size_limit(512 * 1024)
        .dfa_size_limit(128 * 1024)
        .build()
        .ok()
}

// Unlike ranking pasted links, switching from list to detail parsing requires
// an exact match against the entire final URL, including any query string.
pub(super) fn search_is_detail(source: &Value, url: &str) -> bool {
    let pattern = source.get("bookUrlPattern").unwrap_or(&source["ruleBookUrlPattern"]);
    pattern.as_str().map(str::trim).and_then(whole_pattern)
        .is_some_and(|re| re.is_match(url))
}

fn matches(pattern: &str, url: &str) -> Option<bool> {
    let regex = whole_pattern(pattern)?;
    let full = |s: &str| regex.find(s).is_some_and(|m| m.range() == (0..s.len()));
    Some(full(url) || url.split_once('?').is_some_and(|(base, _)| full(base)))
}

pub(super) fn rank(raw: &str, text: &str, shelf: &str) -> Option<Value> {
    let target = pasted_url(text)?;
    let rules: Vec<Rule> = serde_json::from_str(raw).ok()?;
    let books: Vec<String> = serde_json::from_str(shelf).ok()?;
    // Cache results, not compiled automata. A bulk import can contain
    // thousands of copies of the same expression on different mirrors.
    let mut patterns = HashMap::new();
    let scores: Vec<u8> = rules
        .iter()
        .map(|rule| {
            let matched = patterns
                .entry(rule.pattern.as_str())
                .or_insert_with(|| matches(&rule.pattern, target.as_str()));
            let bonus = match matched {
                Some(false) => return 0,
                Some(true) => 3,
                None => 0,
            };
            let direct = affinity(&rule.site, &target);
            bonus
                + if direct == 2 {
                    direct
                } else {
                    direct.max(affinity(&rule.search, &target))
                }
        })
        .collect();
    let existing: Vec<usize> = books
        .iter()
        .enumerate()
        .filter_map(|(i, s)| (web_url(s).as_ref() == Some(&target)).then_some(i))
        .collect();
    Some(json!({"url":target.as_str(), "scores":scores, "existing":existing}))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(text: &str, rules: Value, shelf: Value) -> Value {
        super::super::parse("bookLink", &rules.to_string(), text, &shelf.to_string()).unwrap()
    }

    #[test]
    fn share_copy_and_existing_use_normalized_urls_with_query() {
        let result = run(
            "分享《灯塔》\n链接：(HTTPS://EXAMPLE.test:443/a/../book/1?q=2#目录)。另见 https://other.test",
            json!([]),
            json!(["https://example.test/book/1?q=2", "https://example.test/book/1",
                   "https://EXAMPLE.test/book/1?q=2#cover", "https://user@example.test/book/1?q=2"]),
        );
        assert_eq!(
            result,
            json!({"url":"https://example.test/book/1?q=2","scores":[],"existing":[0,2]})
        );
        let result = run(
            "https://user@bad.test/1 和【http://127.0.0.1:3001/书】",
            json!([]),
            json!([]),
        );
        assert_eq!(result["url"], "http://127.0.0.1:3001/%E4%B9%A6");
    }

    #[test]
    fn patterns_and_site_scores_stay_in_source_order() {
        let expression = r"https://m\.example\.test/b/\d+";
        let rules = json!([
            {"site":"https://other.test"},
            {"site":"https://www.example.test"},
            {"site":"http://m.example.test"},
            {"site":"https://other.test", "pattern":expression},
            {"site":"https://mobile.example.test", "pattern":expression},
            {"site":"https://m.example.test", "pattern":expression},
            {"site":"https://m.example.test", "pattern":r".*/b/2"},
            {"site":"https://other.test", "pattern":r".*\?shared=1"},
            {"site":"https://other.test", "search":"https://m.example.test/find?k={{key}}, {\"method\":\"POST\"}"}
        ]);
        assert_eq!(
            run("https://m.example.test/b/23?shared=1", rules, json!([]))["scores"],
            json!([0, 1, 2, 3, 4, 5, 0, 3, 2])
        );
    }

    #[test]
    fn only_matching_authorities_get_domain_points() {
        let rules = json!([
            {"site":"https://example.test"},
            {"site":"https://www.example.test:3000"},
            {"site":"https://other.test", "search":"http://example.test:3000?q={{key}}"},
            {"site":"https://example.test.evil.test:3000"},
            {"site":"https://api.example.test:3000"},
            {"site":"https://user@example.test:3000"},
            {"site":"https://other.test", "search":"@js:https://example.test:3000"}
        ]);
        assert_eq!(
            run("http://example.test:3000/1", rules, json!([]))["scores"],
            json!([0, 1, 2, 0, 0, 0, 0])
        );
    }

    #[test]
    fn broken_or_excessive_patterns_fall_back_to_site_only() {
        let rules = json!([
            {"site":"https://example.test", "pattern":"(?="},
            {"site":"https://example.test", "pattern":"x{10000000}"},
            {"site":"https://other.test", "pattern":".*".repeat(LINK_LIMIT)},
            {"site":"https://other.test", "pattern":"book"}
        ]);
        assert_eq!(
            run("https://example.test/book", rules, json!([]))["scores"],
            json!([2, 2, 0, 0])
        );
    }

    #[test]
    fn refuse_non_web_options_scripts_and_malformed_authority() {
        for input in [
            "file:///tmp/book.html",
            "ftp://example.test/",
            "content://books/1",
            "intent://open?id=https://example.test",
            "javascript:open('https://example.test')",
            "blob:https://example.test/a",
            "file:///https://example.test",
            "//example.test/book",
            "https:///example.test",
            "http://@example.test",
            "https://u:p@example.test",
            "https://example.test:0",
            "https://example.test:65536",
            "https://example.test\\@other.test",
            "https://example.test/, {\"method\":\"POST\"}",
            "https://example.test/{{key}}",
            "https://example.test/@Js:load()",
            "<js>https://example.test</js>",
            "https://example.test/\0ok",
        ] {
            assert_eq!(
                run(input, json!([]), json!([])),
                json!({"url":""}),
                "{input}"
            );
        }
    }

    #[test]
    fn limit_input_and_serialized_url_in_bytes() {
        let base = "https://example.test/";
        let max = format!("{base}{}", "x".repeat(LINK_LIMIT - base.len()));
        assert_eq!(pasted_url(&max).unwrap().as_str(), max);
        assert!(pasted_url(&(max + "x")).is_none());
        assert!(pasted_url(&format!("{base}{}", "书".repeat(500))).is_none());
    }
}
