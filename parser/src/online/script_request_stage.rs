// SPDX-License-Identifier: AGPL-3.0-only
//! Only the source's own search, detail template and header can supply request code.
//! URLs scraped from other pages never become programs.
use super::super::{Result, INVALID, LARGE, SCRIPT};
use super::{login_form, url_script, Input, Scripts, RESPONSE_HELPERS};
use rquickjs::{Ctx, Function, Value as Js};
use serde_json::{json, Value};

// An alias source can declare its API through jsLib.getHost(). This runs
// without login data. Only the separate header operation receives a string
// from a successful local form, with no page, network, or writable storage.
pub(in super::super) fn source_metadata(
    stage: &str,
    raw: &str,
    base: &str,
    input: &str,
) -> Result<Value> {
    let mut source: Value = serde_json::from_str(raw).map_err(|_| INVALID)?;
    let mut scripts = Scripts::from_source(&mut source, false);
    if stage == "sourceHost" {
        if input.len() > 64 {
            return Err(INVALID);
        }
        scripts.state = super::state::Local::for_device(input);
        let value = scripts.text("getHost.call(globalThis)", "", "", base, Input::Text)?;
        if value.is_empty() || value.len() > 4096 {
            return Err(INVALID);
        }
        return Ok(json!({"origin":value}));
    }
    let args: Value = serde_json::from_str(input).map_err(|_| INVALID)?;
    let opaque = args["value"].as_str().ok_or(INVALID)?;
    let device = args["device"].as_str().ok_or(INVALID)?;
    if opaque.is_empty() || opaque.len() > 8192 || device.len() > 64 {
        return Err(INVALID);
    }
    scripts.state = super::state::Local::for_header(opaque.to_owned(), device.to_owned());
    let header = source["header"].as_str().map(str::trim).ok_or(INVALID)?;
    if !header.starts_with("@js:") && !header.starts_with("<js>") {
        return Err(INVALID);
    }
    let text = scripts.text(login_form::code(header), "", "", base, Input::Text)?;
    if text.len() > 32768 {
        return Err(LARGE);
    }
    let headers: Value = serde_json::from_str(&text).map_err(|_| SCRIPT)?;
    if !headers.is_object() {
        return Err(SCRIPT);
    }
    Ok(json!({"headers":headers}))
}

pub(in super::super) fn run(
    stage: &str,
    raw: &str,
    base: &str,
    input: &str,
    meta: Option<&str>,
    state: std::rc::Rc<super::state::Local>,
) -> Result<Value> {
    let mut source: Value = serde_json::from_str(raw).map_err(|_| INVALID)?;
    if !source.is_object() {
        return Err(INVALID);
    }
    let mut scripts = Scripts::from_source(&mut source, false);
    scripts.state = state;
    if stage == "loginCheck" {
        let mut reply: Value = serde_json::from_str(meta.unwrap_or("{}")).map_err(|_| INVALID)?;
        if let Some(Value::String(id)) = reply.as_object_mut().ok_or(INVALID)?.remove("device") {
            if id.len() > 64 {
                return Err(INVALID);
            }
            scripts.state = super::state::Local::for_device(&id);
        }
        let code = source["loginCheckJs"].as_str().ok_or(INVALID)?;
        let out = scripts.text(
            login_form::code(code),
            input,
            input,
            base,
            Input::Check(&reply.to_string()),
        )?;
        return serde_json::from_str(&out).map_err(|_| SCRIPT);
    }
    let values: Value = serde_json::from_str(input).map_err(|_| INVALID)?;
    let key = values["key"].as_str().unwrap_or_default();
    let page = values["page"]
        .as_i64()
        .and_then(|n| i32::try_from(n).ok())
        .filter(|n| *n >= 1)
        .ok_or(INVALID)?;
    if key.len() > 1024 || base.len() > 8192 {
        return Err(LARGE);
    }
    let mut result = json!({});
    let mut error = SCRIPT;
    let mut eval = |code: &str, value: &str| {
        scripts
            .text(code, value, value, base, Input::Request(key, page))
            .map_err(|reason| {
                error = reason;
                anyhow::anyhow!("request expression")
            })
    };
    let mut build = || -> anyhow::Result<()> {
        if values["search"] == true {
            let raw = source["searchUrl"]
                .as_str()
                .filter(|s| !s.trim().is_empty())
                .or_else(|| source["ruleSearchUrl"].as_str())
                .ok_or_else(|| anyhow::anyhow!("no search"))?
                .trim();
            anyhow::ensure!(!raw.is_empty() && raw.len() <= 65536);
            // Old exports use searchKey both as a parameter name and a
            // placeholder. Keep names and string literals in scripts intact.
            let direct = raw.starts_with("@js:") || raw.starts_with("<js>");
            let fixed = (!direct).then(|| url_script::restore_query(raw)).flatten();
            let rule = if direct {
                std::borrow::Cow::Borrowed(raw)
            } else {
                url_script::normalize_legacy(fixed.as_deref().unwrap_or(raw))
            };
            let mut url = url_script::eval_url_js_segments(&rule, &mut eval)?;
            let scripted = url != rule;
            if scripted {
                url_script::defer_script_key(&mut url, key);
            }
            // Inline code is accepted in a literal template only. In a JS result
            // keep ordinary placeholders, never evaluate text from the keyword.
            if url.contains('{') {
                url = url_script::replace_inline_js(&url, page, |code, input| match code.trim() {
                    "searchKey" => Ok("{{key}}".into()),
                    "searchPage" => Ok(page.to_string()),
                    _ if scripted => anyhow::bail!("computed expression"),
                    _ => eval(code, input),
                })?;
            }
            if url.contains('<') {
                url = url_script::replace_page_choices(&url, page);
            }
            // A JSON POST body can contain a bare key placeholder. Quote it
            // before the host reads options, leaving the actual keyword out
            // of both the source text and the JSON grammar.
            if let (address, Some(options)) = url_script::split_url_options(&url) {
                if options.contains(url_script::KEY) {
                    url = format!("{address},{}", url_script::json(options, url_script::KEY));
                }
            }
            // The optional rewrite must be present on the original literal
            // template. Never evaluate a js option emitted by a previous step.
            if let Some((code, mut options)) = rewrite(raw, &url) {
                let address = url_script::split_url_options(&url).0;
                let root = url::Url::parse(base)?;
                let encoded = url_script::address(address, key, options["charset"].as_str());
                let original = root.join(&encoded)?;
                let mut resolved = eval(&code, original.as_str())?;
                options.as_object_mut().unwrap().remove("js");
                if options.as_object().is_some_and(|v| !v.is_empty()) {
                    resolved.push(',');
                    resolved.push_str(&options.to_string());
                }
                url = resolved;
            }
            anyhow::ensure!(!url.trim().is_empty() && url.len() <= 1024 * 1024);
            result["link"] = Value::String(url);
        } else if let Some(link) = values["detail"].as_str() {
            let template = source["ruleSearch"]["bookUrl"].as_str().unwrap_or_default();
            let resolved = url_script::decorate_detail(template, link, &mut eval)?;
            result["link"] = Value::String(resolved);
        }
        if let Some(raw) = source["header"].as_str() {
            let header = raw.trim();
            if header.starts_with("@js:") || header.starts_with("<js>") {
                let out = eval(login_form::code(header), "")?;
                anyhow::ensure!(out.len() <= 65536);
                let data: Value = serde_json::from_str(&out)?;
                anyhow::ensure!(data.is_object());
                result["headers"] = data;
            }
        }
        Ok(())
    };
    match build() {
        Ok(()) => Ok(result),
        Err(_) => Err(error),
    }
}

fn rewrite(raw: &str, url: &str) -> Option<(String, Value)> {
    let options = url_script::split_url_options(raw).1?;
    let original: Value = serde_json::from_str(options)
        .or_else(|_| serde_json::from_str(&url_script::json(options, url_script::KEY)))
        .ok()?;
    let code = original["js"].as_str()?;
    let current: Value = serde_json::from_str(url_script::split_url_options(url).1?).ok()?;
    if current["js"] != code {
        return None;
    }
    Some((code.to_owned(), current))
}

pub(super) fn install_check(ctx: &Ctx<'_>, meta: &str) -> rquickjs::Result<()> {
    let g = ctx.globals();
    g.set("__reply", ctx.json_parse(meta)?)?;
    ctx.eval::<(), _>(
        r#"
        __reply.body=input;
        __reply.url=baseUrl;
        __reply.code=Number(__reply.code || 200);
        __reply.headers=__reply.headers || [];
        __reply.cookies=[];
        globalThis.__loginRequired=false;
        source.login=source.removeLoginHeader=()=>{globalThis.__loginRequired=true;return false;};
        globalThis.__noRequest=()=>{throw new Error('not available');};
    "#,
    )?;
    let install: Function = ctx.eval(RESPONSE_HELPERS)?;
    let deny: Function = g.get("__noRequest")?;
    install.call((
        g.get::<_, Js>("java")?,
        deny.clone(),
        deny.clone(),
        g.get::<_, Js>("__reply")?,
        deny,
    ))
}

// The app owns HTTP status, headers and destination. The rule may ask the
// reader to authenticate or supply transformed text, never grant access.
pub(super) fn checked_body<'js>(
    ctx: &Ctx<'js>,
    value: Js<'js>,
    base: &str,
) -> rquickjs::Result<String> {
    if ctx.globals().get::<_, bool>("__loginRequired")? {
        return Ok(r#"{"required":true}"#.to_owned());
    }
    let invalid = || rquickjs::Error::new_from_js("loginCheckJs", "page");
    let body = if let Some(object) = value.as_object() {
        let page = object
            .get::<_, Option<rquickjs::Object>>("reply")?
            .unwrap_or_else(|| object.clone());
        let code = page.get::<_, u16>("code")?;
        if code == 401 {
            return Ok(r#"{"required":true}"#.to_owned());
        }
        if !(200..300).contains(&code) || page.get::<_, String>("url")? != base {
            return Err(invalid());
        }
        page.get::<_, String>("body")?
    } else {
        value.as_string().ok_or_else(invalid)?.to_string()?
    };
    if body.trim().is_empty() {
        return Err(invalid());
    }
    Ok(json!({"body":body}).to_string())
}
