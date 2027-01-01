// SPDX-License-Identifier: AGPL-3.0-only
//! Fresh QuickJS globals per field. The host grants bounded HTTP callbacks
//! separately from form submission. Browser state is never a script binding.
use super::{
    list::{ListInput, ListOutput},
    Result, LARGE, SCRIPT,
};
use rquickjs::{function::Func, Context, Function, Object, Runtime, Value};
use std::{
    cell::Cell,
    rc::Rc,
    time::{Duration, Instant},
};

include!(concat!(env!("OUT_DIR"), "/script_modules.rs"));
#[path = "source_helpers.rs"]
mod helpers;
#[path = "login.rs"]
pub(super) mod login;
#[path = "script_request_stage.rs"]
pub(super) mod request;
#[path = "state.rs"]
pub(super) mod state;
pub(super) use login_response::login_error_body;
pub(super) use script_selectors::RowDocument;
use script_selectors::{RowSelection, SavedRows};

const JS_HEAP_LIMIT: usize = 16 * 1024 * 1024;
const JS_HTTP_BODY_LIMIT: usize = 4 * 1024 * 1024;
const LIBRARY: &str = "书源脚本库不可用，请检查地址、校验值或网络";
const TIMEOUT: &str = "书源脚本执行超时";
const DELIVERY: &str = "书源脚本结果过大";
const PAGE_TIME: Duration = Duration::from_secs(4);
// A full TOC can have 16,384 chapters and five rules per chapter. The
// exchange deadline is 15s. Leave time for transport, parsing and cleanup.
const TOC_TIME: Duration = Duration::from_secs(10);
const STEP_TIME: Duration = Duration::from_millis(500);
thread_local! {
    // Set once from the signed application's command frame. Only the
    // disposable lab app accepts HTTP assets on its own loopback.
    pub(super) static HOST: Cell<Option<bool>> = const { Cell::new(None) };
    static HTTP_WAIT: Cell<Duration> = const { Cell::new(Duration::ZERO) };
    static DEADLINE: Cell<Option<Instant>> = const { Cell::new(None) };
    static JS_REQUIRES_WEBVIEW: Cell<bool> = const { Cell::new(false) };
}

fn js_eval_interrupt() -> bool {
    DEADLINE.with(|end| end.get().is_some_and(|until| Instant::now() >= until))
}

// The child has no network client. A parent that did not explicitly
// request this protocol never receives callbacks. The outer deadline is
// enforced by the app even while the engine is waiting for a reply.
fn host_exchange(data: &serde_json::Value, limit: usize) -> std::io::Result<Vec<u8>> {
    use std::io::{self, Read, Write};
    let payload = serde_json::to_vec(data)?;
    if payload.len() > 192 * 1024 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut out = io::stdout().lock();
    let mut input = io::stdin().lock();
    out.write_all(&(payload.len() as u32).to_be_bytes())?;
    out.write_all(&payload)?;
    out.flush()?;
    let mut header = [0; 4];
    input.read_exact(&mut header)?;
    let n = u32::from_be_bytes(header) as usize;
    if n == 0 || n > limit {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut body = vec![0; n];
    input.read_exact(&mut body)?;
    Ok(body)
}

pub(super) fn request_page(request: &str) -> Result<String> {
    let data: serde_json::Value = serde_json::from_str(request).map_err(|_| SCRIPT)?;
    let start = Instant::now();
    let bytes = host_exchange(
        &serde_json::json!({"op":"http","data":data}),
        8 * 1024 * 1024,
    )
    .map_err(|_| SCRIPT)?;
    let elapsed = start.elapsed();
    DEADLINE.with(|limit| limit.set(limit.get().map(|t| t + elapsed)));
    HTTP_WAIT.with(|w| w.set(w.get() + elapsed));
    String::from_utf8(bytes).map_err(|_| SCRIPT)
}

// Only the native reader supplies these fields. Never merge arbitrary page
// objects into globals or persist a previous book in the source's variables.
#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Reading {
    book_url: String,
    toc_url: String,
    url: String,
    index: i32,
    title: String,
    pub(super) next: String,
}

#[derive(serde::Deserialize)]
#[serde(rename_all="camelCase", deny_unknown_fields)]
struct SelectedBook {
    book_url: String,
    #[serde(default)]
    toc_url: String,
    #[serde(default)]
    fields: std::collections::HashMap<String,String>,
}

#[derive(Default)]
pub(super) struct Scripts {
    selected: Option<(String,String)>,
    pub(super) fields: super::fields::Variables,
    pub(super) reading: Option<Reading>,
    pub(super) state: Rc<state::Local>,
    pending_library: Option<serde_json::Value>,
    // Some older sources explicitly eval shared helpers from loginUrl.
    // Keep the source program separate from jsLib and from every form value.
    pending_login: Option<String>,
    login: String,
    library: String,
    site: String,
    name: String,
    vm: Option<Runtime>,
    expires: Option<Instant>,
    catalogue: bool,
    failed: Option<&'static str>,
}

pub(super) enum Input<'a> {
    Text,
    Request(&'a str, i32),
    Form(&'a login::Bindings<'a>),
    Check(&'a str),
    Json(&'a serde_json::Value),
    Element(&'a RowDocument, ego_tree::NodeId),
    JsonRows,
    Links {
        selected: Option<Vec<String>>,
        next_chapter: Option<&'a str>,
        output: &'a mut Vec<String>,
    },
    Elements(&'a RowDocument, Vec<ego_tree::NodeId>),
    Chapter,
}

pub(super) fn format_time(millis: f64) -> String {
    script_dates::local_time(millis)
}

impl Scripts {
    pub(super) fn select_book(&mut self, raw: &str) -> Result<()> {
        if raw.len()>512*1024 {return Err(LARGE)}
        let selected:SelectedBook=serde_json::from_str(raw).map_err(|_|super::INVALID)?;
        if selected.book_url.is_empty() || selected.book_url.len()>65536 || selected.toc_url.len()>65536 {
            return Err(super::INVALID);
        }
        self.selected=Some((selected.book_url,selected.toc_url));
        self.fields.inherit(selected.fields)
    }

    pub(super) fn from_source(source: &mut serde_json::Value, catalogue: bool) -> Self {
        let pending_login = match source["loginUrl"].take() {
            serde_json::Value::String(text) => Some(text),
            _ => None,
        };
        Self {
            pending_login,
            site: source["bookSourceUrl"]
                .as_str()
                .unwrap_or_default()
                .to_owned(),
            name: source["bookSourceName"]
                .as_str()
                .unwrap_or_default()
                .to_owned(),
            ..Self::new(source["jsLib"].take(), catalogue)
        }
    }

    fn new(library: serde_json::Value, catalogue: bool) -> Self {
        Self {
            catalogue,
            pending_library: (!library.is_null()).then_some(library),
            ..Self::default()
        }
    }

    // Dependencies are resolved lazily, never during import or sync.
    fn load_library(raw: serde_json::Value, site: &str) -> Result<String> {
        let raw = match raw {
            serde_json::Value::String(s) => s,
            v @ (serde_json::Value::Object(_) | serde_json::Value::Array(_)) => v.to_string(),
            _ => return Err(SCRIPT),
        };
        let mode = HOST.with(Cell::get);
        script_value::library::compile(&raw, site, mode == Some(true), |asset| {
            anyhow::ensure!(mode.is_some());
            let request =
                serde_json::json!({"op":"library","url":asset.url.as_str(),"digest":asset.digest});
            Ok(host_exchange(&request, script_value::library::EACH)?)
        })
        .map(|value| helpers::prepare(&value))
        .map_err(|_| LIBRARY)
    }

    // A plain read of an existing JSON string has no JS side effects when
    // there is no helper library. Everything else, including numbers, methods
    // and inherited properties, still goes through the normal JS context.
    fn string_field<'a>(script: &str, row: &'a serde_json::Value) -> Option<&'a str> {
        let code = script.trim().trim_end_matches(';').trim_end();
        let key = code
            .strip_prefix("result.")
            .or_else(|| code.strip_prefix("JSON.parse(result)."))?;
        if !matches!(
            key.as_bytes().first(),
            Some(b'a'..=b'z' | b'A'..=b'Z' | b'_' | b'$')
        ) || !key
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'$'))
        {
            return None;
        }
        row.as_object()?.get(key)?.as_str()
    }

    pub(super) fn text(
        &mut self,
        script: &str,
        input: &str,
        document: &str,
        base: &str,
        kind: Input<'_>,
    ) -> Result<String> {
        self.evaluate(script, input, document, base, kind, None, false)
    }

    pub(super) fn links(
        &mut self,
        script: &str,
        selected: Option<Vec<String>>,
        body: &str,
        base: &str,
        next_chapter: Option<&str>,
    ) -> Result<Vec<String>> {
        let mut output = Vec::new();
        let input = Input::Links {
            selected,
            next_chapter,
            output: &mut output,
        };
        self.evaluate(script, body, body, base, input, None, false)?;
        Ok(output)
    }

    pub(super) fn list(
        &mut self,
        script: &str,
        input: ListInput<'_>,
        body: &str,
        base: &str,
        last: bool,
    ) -> Result<ListOutput> {
        let (input, kind) = match input {
            ListInput::Text(text) => (text, Input::Text),
            ListInput::Json(text) => (text, Input::JsonRows),
            ListInput::Nodes(doc, ids) => (body, Input::Elements(doc, ids)),
        };
        let saved = last.then(SavedRows::default);
        let value = self.evaluate(script, input, body, base, kind, saved.clone(), true)?;
        Ok(match saved.and_then(|s| s.take()) {
            Some((doc, ids)) => ListOutput::Rows(doc, ids),
            None => ListOutput::Text(value),
        })
    }

    // Reuse only the interpreter allocation. Fresh globals, row handles, and
    // mutable documents for every field, including two fields on the same row.
    #[allow(clippy::too_many_arguments)]
    fn evaluate(
        &mut self,
        script: &str,
        input: &str,
        document: &str,
        base: &str,
        kind: Input<'_>,
        saved: Option<SavedRows>,
        list: bool,
    ) -> Result<String> {
        if let Some(problem) = self.failed {
            return Err(problem);
        }
        if script.trim().is_empty() {
            return Err(SCRIPT);
        }
        if script.len() > 65536
            || input.len() > JS_HTTP_BODY_LIMIT
            || document.len() > JS_HTTP_BODY_LIMIT
        {
            return Err(LARGE);
        }
        if let Some(raw) = self.pending_library.take() {
            self.library = Self::load_library(raw, &self.site).map_err(|error| {
                self.failed = Some(error);
                error
            })?;
        }
        let now = Instant::now();
        let budget = if self.catalogue { TOC_TIME } else { PAGE_TIME };
        let end = *self.expires.get_or_insert(now + budget);
        if now >= end {
            self.failed = Some(TIMEOUT);
            return Err(TIMEOUT);
        }
        if self.library.is_empty() {
            if let Input::Json(row) = &kind {
                if let Some(value) = Self::string_field(script, row) {
                    return Ok(value.to_owned());
                }
            }
        }
        let uses_login = !matches!(&kind, Input::Form(_))
            && (script.contains("loginUrl") || self.library.contains("loginUrl"));
        if uses_login {
            if let Some(program) = self.pending_login.take() {
                if program.len() > 512 * 1024 {
                    self.failed = Some(LARGE);
                    return Err(LARGE);
                }
                self.login = helpers::login_program(&program);
            }
        }
        let mut prepared = helpers::prepare(script);
        if uses_login {
            // Old Rhino scripts can introduce the same global in the nested
            // eval and in the caller. Keep block/function locals lexical.
            prepared = legacy_script::demote_global_lexicals(&prepared);
        }
        if self.vm.is_none() {
            let vm = Runtime::new().map_err(|_| SCRIPT)?;
            vm.set_memory_limit(JS_HEAP_LIMIT);
            vm.set_max_stack_size(512 * 1024);
            vm.set_interrupt_handler(Some(Box::new(js_eval_interrupt)));
            self.vm = Some(vm);
        }
        let vm = self.vm.as_ref().ok_or(SCRIPT)?;
        let context = Context::full(vm).map_err(|_| SCRIPT)?;
        JS_REQUIRES_WEBVIEW.with(|flag| flag.set(false));
        HTTP_WAIT.with(|w| w.set(Duration::ZERO));
        DEADLINE.with(|limit| limit.set(Some(end.min(now + STEP_TIME))));
        let mut form = None;
        let checked = if let Input::Check(meta) = &kind {
            Some(*meta)
        } else {
            None
        };
        let evaluated = context.with(|ctx| -> rquickjs::Result<String> {
            script_value::bind(&ctx, input, Some(document), base)?;
            let java = Object::new(ctx.clone())?;
            java.set("__select", Func::new(script_selectors::query))?;
            let chapter = matches!(kind, Input::Chapter);
            let request = matches!(kind, Input::Request(..));
            let mut links = None;
            let row = match kind {
                Input::Links {
                    selected,
                    next_chapter,
                    output,
                } => {
                    if let Some(values) = selected {
                        ctx.globals().set("result", values)?;
                    }
                    if let Some(next) = next_chapter {
                        ctx.globals().set("nextChapterUrl", next)?;
                    }
                    links = Some(output);
                    None
                }
                Input::Request(key, page) => {
                    ctx.globals().set("key", key)?;
                    ctx.globals().set("page", page)?;
                    None
                }
                Input::Form(bindings) => {
                    form = Some(bindings);
                    None
                }
                Input::Check(_) => None,
                Input::Json(_) => {
                    java.set("__jsonField", true)?;
                    None
                }
                Input::JsonRows => {
                    java.set("__jsonRows", true)?;
                    None
                }
                Input::Element(doc, id) => Some((doc.clone(), RowSelection::One(id))),
                Input::Elements(doc, ids) => Some((doc.clone(), RowSelection::List(Rc::new(ids)))),
                _ => None,
            };
            if row.is_some() {
                java.set("__htmlRow", true)?;
            }
            java.set(
                "__selectors",
                Func::new(move |ctx| script_selectors::loader(ctx, row.clone(), saved.clone())),
            )?;
            java.set("toNumChapter", Func::new(script_selectors::chapter_number))?;
            ctx.globals().set("java", java.clone())?;
            static INIT: script_value::Builtin = script_value::Builtin::new(PRELUDE);
            INIT.eval::<()>(&ctx)?;
            let variables = form.is_none()
                && checked.is_none()
                && (self.state.connected()
                    || state::needed(script)
                    || state::needed(&self.library));
            if variables
                || uses_login
                || form.is_some()
                || checked.is_some()
                || helpers::needed(script)
                || helpers::needed(&self.library)
            {
                helpers::install(&ctx, &java, &self.site, &self.name, self.state.device())?;
            }
            if variables {
                state::install(&ctx, &java, &self.state)?;
            }
            if self.selected.is_some() || script.contains("book.") || self.library.contains("book.") || script.contains("java.get(") {
                let book = if variables {
                    ctx.globals().get::<_,Object>("book")?
                } else {
                    Object::new(ctx.clone())?
                };
                if let Some((url,toc))=&self.selected {
                    book.set("bookUrl",url.as_str())?;
                    book.set("tocUrl",toc.as_str())?;
                }
                if let Some(fields)=self.fields.snapshot() {
                    // Bind a read-only row projection, separate from the
                    // persistent per-source and account variables.
                    let values=ctx.json_parse(fields.to_string())?;
                    static READ:script_value::Builtin=script_value::Builtin::new(
                        r#"((book,java,fields)=>{
                            const has=k=>Object.prototype.hasOwnProperty.call(fields,k);
                            const get=java.get;
                            book.getVariable=k=>has(k)?fields[k]:'';
                            java.get=(k,...rest)=>has(k)?fields[k]:(get?get(k,...rest):'');
                        })"#);
                    let install:Function=READ.eval(&ctx)?;
                    install.call::<_,()>((book.clone(),java.clone(),values))?;
                } else if !variables {
                    book.set("getVariable",Func::new(|_:String|String::new()))?;
                }
                ctx.globals().set("book",book)?;
            }
            if let Some(page) = &self.reading {
                let globals = ctx.globals();
                let book = if variables {
                    globals.get::<_, Object>("book")?
                } else {
                    Object::new(ctx.clone())?
                };
                book.set("bookUrl", page.book_url.as_str())?;
                book.set("tocUrl", page.toc_url.as_str())?;
                globals.set("book", book)?;
                let chapter = Object::new(ctx.clone())?;
                chapter.set("url", page.url.as_str())?;
                chapter.set("title", page.title.as_str())?;
                chapter.set("index", page.index)?;
                globals.set("chapter", chapter)?;
                globals.set("title", page.title.as_str())?;
                globals.set("nextChapterUrl", page.next.as_str())?;
            }
            if uses_login {
                let source: Object = ctx.globals().get("source")?;
                source.set("loginUrl", self.login.as_str())?;
            }
            if let Some(bindings) = form {
                bindings.install(&ctx)?;
            }
            if let Some(meta) = checked {
                request::install_check(&ctx, meta)?;
            }
            let program = if self.library.is_empty() {
                prepared
            } else {
                format!("{}\n;\n{prepared}", self.library)
            };
            let value = if request {
                // Credit only time actually yielded. Keep the original CPU
                // limit, a finite wait allowance, and the shared page budget.
                let remaining = Cell::new(Duration::from_millis(1800));
                script_value::eval_with_wait(&ctx, &program, move |elapsed| {
                    let credit = remaining.get().min(elapsed);
                    remaining.set(remaining.get() - credit);
                    DEADLINE.with(|limit| {
                        let page_end = end + HTTP_WAIT.with(Cell::get);
                        limit.set(limit.get().map(|t| (t + credit).min(page_end)));
                    });
                })?
            } else {
                script_value::eval(&ctx, &program)?
            };
            if value.is_promise() {
                return Err(rquickjs::Error::WouldBlock);
            }
            if checked.is_some() {
                return request::checked_body(&ctx, value, base);
            }
            if let Some(output) = links {
                *output = script_value::links(value)
                    .map_err(|_| rquickjs::Error::new_from_js("pagination", "links"))?;
                return Ok(String::new());
            }
            if list && value.is_object() {
                if let Some(convert) = java.get::<_, Option<Function>>("__listMarkup")? {
                    if let Some(html) = convert.call::<_, Option<String>>((value.clone(),))? {
                        return Ok(html);
                    }
                }
            }
            if chapter
                && value.is_undefined()
                && script
                    .trim_end_matches(|c: char| c == ';' || c.is_whitespace())
                    .ends_with('}')
            {
                let output: Value = ctx.globals().get("result")?;
                if let Some(text) = output.as_string() {
                    let updated = text.to_string()?;
                    if updated != input {
                        return Ok(updated);
                    }
                }
            }
            let output = if chapter {
                script_value::chapter_output(&ctx, value, script, input)?
            } else {
                script_value::stringify(&ctx, value)?
            };
            if let Some(bindings) = form {
                bindings.capture(&ctx)?;
            }
            Ok(output)
        });
        let expired = js_eval_interrupt();
        self.expires = Some(end + HTTP_WAIT.with(Cell::get));
        DEADLINE.with(|limit| limit.set(None));
        drop(context);
        // No queued jobs or pending exceptions can enter a later field.
        if expired || evaluated.is_err() || vm.is_job_pending() {
            self.vm = None;
        }
        if expired {
            self.failed = Some(TIMEOUT);
            return Err(TIMEOUT);
        }
        if JS_REQUIRES_WEBVIEW.with(Cell::get) {
            return Err(SCRIPT);
        }
        let output = evaluated.map_err(|_| SCRIPT)?;
        if output.len() > JS_HTTP_BODY_LIMIT {
            return Err(DELIVERY);
        }
        Ok(output)
    }
}
