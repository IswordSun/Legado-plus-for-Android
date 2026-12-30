// SPDX-License-Identifier: AGPL-3.0-only
//! One parser process per interactive form. Raw controls, JS, user input and
//! step state live only for this attempt. The activity returns an index and
//! values, never JS. Interactive waits do not consume the QuickJS CPU budget.
use super::super::SCRIPT;
use super::{helpers, login_form as form, Input, Scripts, DEADLINE, RESPONSE_HELPERS};
use anyhow::{anyhow, ensure, Result};
use rquickjs::{function::Func, Ctx, Function, Object, Value as Js};
use serde_json::{json, Value};
use std::{
    cell::{Cell, RefCell},
    io::{self, Read, Write},
    rc::Rc,
    time::Instant,
};

fn send(event: &Value) -> io::Result<()> {
    let data = serde_json::to_vec(event)?;
    if data.len() > form::MAX_FRAME {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut out = io::stdout().lock();
    out.write_all(&(data.len() as u32).to_be_bytes())?;
    out.write_all(&data)?;
    out.flush()
}
fn receive() -> Result<Value> {
    let mut input = io::stdin().lock();
    let mut size = [0; 4];
    input.read_exact(&mut size)?;
    let n = u32::from_be_bytes(size) as usize;
    ensure!((1..=form::MAX_FRAME).contains(&n));
    let mut data = vec![0; n];
    input.read_exact(&mut data)?;
    let v: Value = serde_json::from_slice(&data)?;
    ensure!(v.is_object());
    Ok(v)
}
fn exchange(data: &str, count: &Cell<usize>) -> Result<String> {
    ensure!(count.get() < 16 && data.len() <= form::MAX_FRAME);
    count.set(count.get() + 1);
    let spec: Value = serde_json::from_str(data)?;
    ensure!(spec.is_object());
    let before = Instant::now();
    send(&json!({"op":"request","data":spec}))?;
    let reply = receive()?;
    DEADLINE.with(|d| d.set(d.get().map(|end| end + before.elapsed())));
    Ok(reply.to_string())
}

pub(in super::super) struct Bindings<'a> {
    program: &'a str,
    state: &'a Value,
    fields: &'a Value,
    pending: &'a RefCell<Value>,
    calls: Option<Rc<Cell<usize>>>,
}
impl Bindings<'_> {
    pub(super) fn install<'js>(&self, ctx: &Ctx<'js>) -> rquickjs::Result<()> {
        let g = ctx.globals();
        let api = g.get::<_, Object>("source")?;
        api.set("loginUrl", self.program)?;
        g.set("__loginFields", ctx.json_parse(self.fields.to_string())?)?;
        g.set("__loginState", ctx.json_parse(self.state.to_string())?)?;
        let pending = ctx.json_parse(self.pending.borrow().to_string())?;
        let send = self.calls.clone().map(|calls| {
            Func::new(move |data: String| {
                exchange(&data, &calls).map_err(|_| rquickjs::Error::new_from_js("form", "reply"))
            })
        });
        let install: Function = ctx.eval(include_str!("login_bridge.js"))?;
        let response: Function = ctx.eval(RESPONSE_HELPERS)?;
        let snapshot: Function =
            install.call((api, g.get::<_, Js>("java")?, pending, send, response))?;
        g.set("__snapshot", snapshot)
    }
    pub(super) fn capture(&self, ctx: &Ctx<'_>) -> rquickjs::Result<()> {
        let snapshot: Function = ctx.globals().get("__snapshot")?;
        let raw: String = snapshot.call(())?;
        let invalid = || rquickjs::Error::new_from_js("form", "state");
        if raw.len() > form::MAX_FRAME {
            return Err(invalid());
        }
        let data: Value = serde_json::from_str(&raw).map_err(|_| invalid())?;
        if !data["headers"].is_object() || !data["vars"].is_object() {
            return Err(invalid());
        }
        self.pending.replace(data);
        Ok(())
    }
}

fn run_form(raw: &str, device: &str) -> Result<()> {
    ensure!(device.len() <= 64);
    let mut source: Value = serde_json::from_str(raw)?;
    let url = source["bookSourceUrl"]
        .as_str()
        .ok_or_else(|| anyhow!("site"))?
        .to_owned();
    let js = source["loginUrl"]
        .as_str()
        .ok_or_else(|| anyhow!("no login"))?
        .trim();
    ensure!(
        !js.is_empty()
            && js.len() <= 512 * 1024
            && !js.starts_with("https:")
            && !js.starts_with("http:")
    );
    let program = helpers::login_program(js);
    let ui = match &source["loginUi"] {
        Value::String(t) => t.trim().to_owned(),
        Value::Null => String::new(),
        value => value.to_string(),
    };
    ensure!(ui.len() <= form::MAX_FRAME);
    let v2 = form::is_v2(&ui);
    let mut scripts = Scripts::from_source(&mut source, false);
    scripts.state = super::state::Local::for_device(device);
    let pending = RefCell::new(json!({"headers":{},"opaque":"","vars":{}}));
    let calls = Rc::new(Cell::new(0));
    let mut eval = |code: &str, state: &Value, fields: &Value, submit: bool| -> Result<String> {
        scripts.expires = None;
        let binding = Bindings {
            program: &program,
            state,
            fields,
            pending: &pending,
            calls: submit.then(|| calls.clone()),
        };
        scripts
            .text(code, "", "", &url, Input::Form(&binding))
            .map_err(|_| anyhow!("script"))
    };
    let mut state = json!({});
    let mut items = form::controls(&ui, v2, |code| eval(code, &state, &json!({}), false))?;
    let mut retry = false;
    for step in 0..form::MAX_STEPS {
        let safe = form::render(&items, v2)?;
        send(&json!({"op":"form","items":safe,"step":step,"retry":retry}))?;
        let data = receive()?;
        ensure!(data["step"].as_u64() == Some(step as u64));
        let index = data["index"]
            .as_u64()
            .and_then(|v| usize::try_from(v).ok())
            .ok_or_else(|| anyhow!("index"))?;
        let command = match form::action(&items, &safe, index, v2)? {
            form::Action::Link(url) => {
                ensure!(url.len() <= 4096);
                return Ok(send(&json!({"op":"unsupported"}))?);
            }
            form::Action::Script(code) => code,
        };
        let fields = form::collect_input(&items, &safe, &data["fields"], v2, ui.is_empty())?;
        let before = pending.borrow().clone();
        let output = eval(&form::submit_script(&command), &state, &fields, true)?;
        let mut result = form::parse_result(&output, v2)?;
        if !form::rejected(&result) && v2 && result["login"].is_object() {
            let output = eval(
                &form::submit_script("login()"),
                &state,
                &result["login"],
                true,
            )?;
            result = form::parse_result(&output, false)?;
        }
        if form::rejected(&result) {
            pending.replace(before);
            retry = true;
            continue;
        }
        if v2 && !form::confirmed(&result) {
            if result["close"] == true {
                return Ok(send(&json!({"op":"close"}))?);
            }
            if result["state"].is_object() {
                state = result["state"].take();
                items = form::controls(&ui, true, |code| eval(code, &state, &json!({}), false))?;
                retry = false;
                continue;
            }
        }
        let pending = pending.borrow();
        let headers = &pending["headers"];
        let opaque = pending["opaque"].as_str().unwrap_or_default();
        let changed = (!opaque.is_empty() && before["opaque"] != opaque)
            || (headers != &before["headers"]
                && headers.as_object().is_some_and(|obj| !obj.is_empty()));
        if !form::confirmed(&result) && !changed {
            return Ok(send(&json!({"op":"unconfirmed"}))?);
        }
        return Ok(send(
            &json!({"op":"complete","headers":headers,"opaque":opaque}),
        )?);
    }
    Err(anyhow!("too many steps"))
}

pub(in super::super) fn run(raw: &str, device: &str) -> io::Result<()> {
    if run_form(raw, device).is_err() {
        send(&json!({"op":"error","problem":SCRIPT}))?;
    }
    Ok(())
}
