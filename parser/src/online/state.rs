// SPDX-License-Identifier: AGPL-3.0-only
//! A single parser call owns one snapshot. The app chooses the source and
//! publishes changes only if this whole parse succeeds. Login uses a different
//! process/channel and never receives this snapshot.
use super::script_store::{self as store, Changes, State, Values, Variables};
use rquickjs::{function::Func, Ctx, Object, Value};
use serde::{de::DeserializeOwned, Deserialize, Serialize};
use serde_json::{json, Value as Json};
use std::{cell::RefCell, io, rc::Rc};

#[derive(Default, Serialize, Deserialize)]
struct Vars {
    default: Option<String>,
    named: Values<String>,
}

#[derive(Default)]
pub(crate) struct Local {
    vars: RefCell<Vars>,
    cache: RefCell<State>,
    // Keep the last accepted revision to roll back oversized writes without
    // copying either map on every get() in a long catalogue.
    saved: RefCell<[String; 3]>,
    dirty: std::cell::Cell<bool>,
    device: String,
    // Set only by the private HTTP header operation. This field never
    // reaches the ordinary script snapshot or a selector/response.
    header: Option<String>,
    // A single page shares this allowance, including every catalogue row.
    channel: RefCell<Option<Channel>>,
}

type Fetch = dyn Fn(&str) -> super::super::Result<String>;
struct Channel {
    call: Box<Fetch>,
    count: usize,
    total: usize,
    failed: bool,
}

fn decode<T: Default + DeserializeOwned>(s: &str) -> io::Result<T> {
    if s.len() > store::MAX_FILE {
        return Err(io::ErrorKind::InvalidData.into());
    }
    if s.is_empty() {
        return Ok(T::default());
    }
    Ok(serde_json::from_str(s)?)
}

fn encode(v: &impl Serialize) -> io::Result<String> {
    let data = serde_json::to_string(v)?;
    if data.len() > store::MAX_FILE {
        return Err(io::ErrorKind::InvalidData.into());
    }
    Ok(data)
}

impl Local {
    pub(crate) fn load(input: &str) -> io::Result<Rc<Self>> {
        let mut fields: Vec<String> = serde_json::from_str(input)?;
        let device = if fields.len() == 4 {
            fields.pop().unwrap()
        } else {
            String::new()
        };
        let saved: [String; 3] = fields.try_into().map_err(|_| io::ErrorKind::InvalidData)?;
        if device.len() > 64 {
            return Err(io::ErrorKind::InvalidData.into());
        }
        let cache = State {
            disk: decode(&saved[1])?,
            memory: decode(&saved[2])?,
        };
        Ok(Rc::new(Self {
            vars: RefCell::new(decode(&saved[0])?),
            cache: RefCell::new(cache),
            saved: RefCell::new(saved),
            device,
            ..Self::default()
        }))
    }

    pub(crate) fn for_device(device: &str) -> Rc<Self> {
        Rc::new(Self {
            device: device.to_owned(),
            ..Self::default()
        })
    }

    pub(super) fn device(&self) -> &str {
        &self.device
    }

    pub(crate) fn for_header(header: String, device: String) -> Rc<Self> {
        Rc::new(Self {
            header: Some(header),
            device,
            ..Self::default()
        })
    }

    pub(crate) fn connect(&self, call: impl Fn(&str) -> super::super::Result<String> + 'static) {
        self.channel.replace(Some(Channel {
            call: Box::new(call),
            count: 0,
            total: 0,
            failed: false,
        }));
    }

    pub(super) fn connected(&self) -> bool {
        self.channel.borrow().is_some()
    }

    fn request(&self, data: String) -> rquickjs::Result<String> {
        let fail = || rquickjs::Error::new_from_js("source", "request");
        let mut slot = self.channel.borrow_mut();
        let channel = slot.as_mut().ok_or_else(fail)?;
        if channel.failed || channel.count >= 8 || data.len() > 128 * 1024 {
            channel.failed = true;
            return Err(fail());
        }
        // A caught transport failure must not turn a truncated page into
        // authoritative book text or publish new variables.
        channel.failed = true;
        channel.count += 1;
        let value = (channel.call)(&data).map_err(|_| fail())?;
        // ScriptHost accounts for the 8 MiB of decoded response bodies.
        // Separately bound the pipe, including headers and JSON escaping.
        channel.total += value.len();
        if channel.total > 16 * 1024 * 1024 {
            return Err(fail());
        }
        channel.failed = false;
        Ok(value)
    }

    pub(crate) fn finish(&self, parsed: super::super::Result<Json>) -> super::super::Result<Json> {
        if self.channel.take().is_some_and(|c| c.failed) {
            return Err(super::super::SCRIPT);
        }
        let mut result = parsed?;
        self.publish(&mut result);
        Ok(result)
    }

    pub(crate) fn publish(&self, result: &mut Json) {
        if self.dirty.get() && result.is_object() && result.get("problem").is_none() {
            result["__scriptState"] = json!(*self.saved.borrow());
        }
    }
}

impl Variables for Local {
    fn find(&self, key: Option<&str>) -> Option<String> {
        let vars = self.vars.borrow();
        match key {
            Some(k) => vars.named.get(k).cloned(),
            None => vars.default.clone(),
        }
    }

    fn put(&self, key: Option<String>, value: Option<String>) -> bool {
        if value.as_ref().is_some_and(|v| v.len() > store::MAX_VALUE) {
            return false;
        }
        let mut vars = self.vars.borrow_mut();
        match (key, value) {
            (Some(key), Some(text)) => {
                if !store::insert(&mut vars.named, key, text) {
                    return false;
                }
            }
            (Some(key), None) => {
                vars.named.remove(&key);
            }
            (None, value) => vars.default = value,
        }
        let mut saved = self.saved.borrow_mut();
        let Ok(text) = encode(&*vars) else {
            *vars = decode(&saved[0]).unwrap_or_default();
            return false;
        };
        saved[0] = text;
        self.dirty.set(true);
        true
    }
}

impl store::Storage for Rc<Local> {
    fn access<T>(&self, apply: impl FnOnce(&mut State, &mut Changes) -> T) -> io::Result<T> {
        let mut cache = self.cache.borrow_mut();
        cache.expire();
        let mut changes = Changes::default();
        let value = apply(&mut cache, &mut changes);
        let mut saved = self.saved.borrow_mut();
        if changes.disk {
            let Ok(disk) = encode(&cache.disk) else {
                cache.disk = decode(&saved[1])?;
                cache.memory = decode(&saved[2])?;
                return Err(io::ErrorKind::InvalidData.into());
            };
            saved[1] = disk;
            self.dirty.set(true);
        }
        if changes.memory {
            let Ok(memory) = encode(&cache.memory) else {
                cache.memory = decode(&saved[2])?;
                return Err(io::ErrorKind::InvalidData.into());
            };
            saved[2] = memory;
            self.dirty.set(true);
        }
        if let Some((key, text)) = changes.memo {
            if store::insert(&mut cache.memory, key, Json::String(text)) {
                if let Ok(memory) = encode(&cache.memory) {
                    saved[2] = memory;
                    self.dirty.set(true);
                } else {
                    cache.memory = decode(&saved[2])?;
                }
            }
        }
        Ok(value)
    }
}

pub(super) fn needed(text: &str) -> bool {
    text.contains("cache")
        || text.contains("Variable")
        || text.contains("source")
        || text.contains("java.get(")
        || text.contains("java.put(")
}

fn stringify(value: Value<'_>) -> String {
    let ctx = value.ctx().clone();
    super::script_value::stringify(&ctx, value).unwrap_or_default()
}

pub(super) fn install<'js>(
    ctx: &Ctx<'js>,
    java: &Object<'js>,
    local: &Rc<Local>,
) -> rquickjs::Result<()> {
    let globals = ctx.globals();
    let source: Object<'_> = globals.get("source")?;
    store::install_source(&source, local.clone())?;
    let opaque = local.header.clone();
    source.set("getLoginHeader", Func::new(move || opaque.clone()))?;
    let book = Object::new(ctx.clone())?;
    // No book key is available in a search/request stage. A write here must
    // never be promoted to a value shared by all books.
    store::install_variable_methods(|_| None, &book, None, Some(local.clone()))?;
    globals.set("book", book)?;
    globals.set(
        "cache",
        store::object(ctx.clone(), local.clone(), stringify)?,
    )?;
    let get: rquickjs::Function<'_> = source.get("get")?;
    if local.connected() {
        let reference = local.clone();
        let call = Func::new(move |payload: String| reference.request(payload));
        use super::script_value::Builtin;
        static RESPONSE: Builtin = Builtin::new(super::RESPONSE_HELPERS);
        static BRIDGE: Builtin = Builtin::new(
            r#"((java,response,call,get)=>{
            response(java,(method,url,body,headers)=>{
                const raw=call(JSON.stringify({method,url,body,headers}));
                return JSON.parse(raw);
            },get);
            java.ajax=(url,headers)=>java.connect(url,headers).body();
        })"#,
        );
        let response: rquickjs::Function = RESPONSE.eval(ctx)?;
        let install: rquickjs::Function = BRIDGE.eval(ctx)?;
        install.call::<_, ()>((java.clone(), response, call, get))?;
    } else {
        java.set("get", get)?;
    }
    let vars = local.clone();
    java.set(
        "put",
        Func::new(move |key: String, value: Value<'_>| {
            // The network overload is intentionally not available in field scripts.
            if key.is_empty() || key.starts_with("http:") || key.starts_with("https:") {
                return String::new();
            }
            let text = stringify(value);
            if vars.put(Some(key), Some(text.clone())) {
                text
            } else {
                String::new()
            }
        }),
    )
}
