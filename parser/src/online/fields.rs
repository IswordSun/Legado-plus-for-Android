// SPDX-License-Identifier: AGPL-3.0-only
//! Row-local Legado directives and inline selectors. Only the authored rule
//! is scanned. Returned strings never become new selectors, scripts or regexes.
use super::{
    bounded, check, js::Scripts, rule_analyzer, Input, Result, Row, INVALID, LARGE, SCRIPT,
};
use std::{borrow::Cow, collections::HashMap, sync::LazyLock};

const MAX_FIELDS: usize = 256;
const MAX_BYTES: usize = 256 * 1024;

#[derive(Default)]
pub(super) struct Variables {
    values: HashMap<String, String>,
    inherited: HashMap<String, String>,
    bytes: usize,
}

impl Variables {
    pub fn inherit(&mut self, values: HashMap<String,String>) -> Result<()> {
        for (name, value) in values { self.put(&name,value)?; }
        self.inherited=std::mem::take(&mut self.values);
        self.bytes=0;
        Ok(())
    }

    pub fn snapshot(&self) -> Option<serde_json::Value> {
        if self.inherited.is_empty() && self.values.is_empty() { return None }
        let fields=self.inherited.iter().chain(&self.values)
            .map(|(k,v)|(k.clone(),serde_json::Value::String(v.clone()))).collect();
        Some(serde_json::Value::Object(fields))
    }

    pub fn clear(&mut self) {
        self.values.clear();
        self.bytes = 0;
    }

    pub fn get(&self, key: &str) -> &str {
        let name = key.trim();
        self.values.get(name).or_else(||self.inherited.get(name)).map_or("", String::as_str)
    }

    pub fn put(&mut self, key: &str, value: String) -> Result<()> {
        let key = key.trim();
        if key.is_empty() || key.len() > 8192 || value.len() > 65536 {
            return Err(INVALID);
        }
        let old = self.values.get(key);
        let size =
            self.bytes + key.len() + value.len() - old.map_or(0, |old| key.len() + old.len());
        if size > MAX_BYTES || (old.is_none() && self.values.len() >= MAX_FIELDS) {
            return Err(LARGE);
        }
        self.values.insert(key.to_owned(), value);
        self.bytes = size;
        Ok(())
    }
}

pub(super) fn select(
    row: &Row<'_>,
    rule: &str,
    base: &str,
    scripts: &mut Scripts,
) -> Result<String> {
    let selector = bindings(row, rule, base, scripts)?;
    let lower = selector.to_ascii_lowercase();
    if !lower.contains("@get:") {
        check(&selector)?;
        return row.extract(&selector, base, Some(scripts));
    }

    let mut text = String::new();
    let mut offset = 0;
    while let Some((start, _)) = rule_analyzer::find_next_delimiter(&lower, &["@get:"], offset) {
        let part = &selector[offset..start];
        check(part)?;
        bounded(&mut text, &inline(row, part, base, scripts)?)?;
        let declaration = selector[start + 5..].trim_start();
        let (end, _) = rule_analyzer::find_next_delimiter(declaration, &["}"], 0).ok_or(INVALID)?;
        if !declaration.starts_with('{') || end <= 1 {
            return Err(INVALID);
        }
        bounded(&mut text, scripts.fields.get(&declaration[1..end]))?;
        offset = selector.len() - declaration.len() + end + 1;
    }
    if offset == 0 {
        check(&selector)?;
        return row.extract(&selector, base, Some(scripts));
    }
    let part = &selector[offset..];
    check(part)?;
    bounded(&mut text, &inline(row, part, base, scripts)?)?;
    Ok(text)
}

fn inline(row: &Row<'_>, part: &str, base: &str, scripts: &mut Scripts) -> Result<String> {
    if part.contains("{{") {
        row.extract(part, base, Some(scripts))
    } else {
        Ok(part.to_owned())
    }
}

fn bindings<'a>(
    row: &Row<'_>,
    rule: &'a str,
    base: &str,
    scripts: &mut Scripts,
) -> Result<Cow<'a, str>> {
    if !rule.contains("@p") && !rule.contains("@P") {
        return Ok(Cow::Borrowed(rule));
    }
    let lower = rule.to_ascii_lowercase();
    let mut rest = 0;
    let mut out = String::new();
    let mut count = 0;
    while let Some((at, _)) = rule_analyzer::find_next_delimiter(&lower, &["@put:"], rest) {
        let object = rule[at + 5..].trim_start();
        if !object.starts_with('{') {
            return Err(INVALID);
        }
        let (end, _) = rule_analyzer::find_next_delimiter(object, &["}"], 0).ok_or(INVALID)?;
        let pairs = rule_analyzer::field_assignments(&object[1..end], MAX_FIELDS).ok_or(INVALID)?;
        count += pairs.len();
        if count > MAX_FIELDS {
            return Err(LARGE);
        }
        for (key, field) in pairs {
            check(&field)?;
            let (path, regex) = rule_analyzer::split_field_replacement(&field);
            let mut value = row.extract(path, base, Some(scripts))?;
            if let Some(regex) = regex {
                value = super::Patterns::default().replace(value, regex, false)?;
            }
            scripts.fields.put(&key, value)?;
        }
        out.push_str(&rule[rest..at]);
        rest = rule.len() - object.len() + end + 1;
    }
    if rest == 0 {
        return Ok(Cow::Borrowed(rule));
    }
    out.push_str(&rule[rest..]);
    Ok(Cow::Owned(out))
}

pub(super) fn expression(
    row: &Row<'_>,
    code: &str,
    base: &str,
    scripts: &mut Scripts,
) -> Result<String> {
    // Avoid a JS realm, library parsing and a fresh copy of the row for
    // every timestamp in a long catalogue. Use the very same date backend.
    static TIME: LazyLock<regex::Regex> = LazyLock::new(|| {
        regex::Regex::new(
        r#"^java\.timeFormat\(\s*java\.getString\(\s*['"](\$[.\w\[\]-]+)['"]\s*\)\s*(\*\s*1000)?\s*\)$"#
    ).unwrap()
    });
    if let Some(m) = TIME.captures(code) {
        let value = row.read(&m[1]);
        let Ok(stamp) = value.trim().parse::<f64>() else {
            return Ok(String::new());
        };
        return Ok(super::js::format_time(if m.get(2).is_some() {
            stamp * 1000.0
        } else {
            stamp
        }));
    }
    if code.is_empty() || code.len() > 65536 {
        return Err(SCRIPT);
    }
    let input = row.markup();
    let kind = match row {
        Row::Json(v) if v.is_object() || v.is_array() => Input::Json(v),
        Row::Html(el, doc) => Input::Element(doc, el.id()),
        _ => Input::Text,
    };
    scripts.text(code, &input, &input, base, kind)
}
