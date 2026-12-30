// SPDX-License-Identifier: AGPL-3.0-only
//! Pure helpers in both text and form contexts. No object here owns a session.
use super::{android_chinese::Conversion, legacy_script, script_dates, script_request, url_script};
use base64::{engine::general_purpose::STANDARD, Engine};
use rquickjs::{
    function::{Func, Opt},
    Ctx, Object, Result,
};

pub(super) fn login_program(script: &str) -> String {
    legacy_script::demote_global_lexicals(&legacy_script::prepare_legacy_js_script(
        super::login_form::code(script),
    ))
}

pub(super) fn prepare(script: &str) -> String {
    let prepared = if script.contains("with") || script.contains("this") {
        legacy_script::prepare_legacy_js_script(script)
    } else {
        script.to_owned()
    };
    if prepared.contains('=') || prepared.contains("for") {
        legacy_script::prepend_undeclared_vars(&prepared)
    } else {
        prepared
    }
}

pub(super) fn needed(s: &str) -> bool {
    s.contains("source")
        || s.contains("Base64")
        || s.contains("DigestUtil")
        || s.contains("java")
            && [
                "encode",
                "decode",
                "base64",
                "digest",
                "md5",
                "toURL",
                "now",
                "timeFormat",
                "HMac",
                "hmac",
                "Hmac",
                "toast",
                "log",
                "Toast",
                "getWebViewUA",
                "deviceID",
                "androidId",
                "hexDecodeToString",
                "t2s",
                "s2t",
            ]
            .iter()
            .any(|k| s.contains(k))
}

fn encode_uri(input: String, charset: Opt<Option<String>>) -> String {
    let label = charset.0.flatten();
    let Some(encoding) = encoding_rs::Encoding::for_label_no_replacement(
        label.as_deref().unwrap_or("utf-8").as_bytes(),
    ) else {
        return String::new();
    };
    let data = url_script::encoded_bytes(&input, encoding);
    url::form_urlencoded::byte_serialize(&data).collect()
}

pub(super) fn install<'js>(
    ctx: &Ctx<'js>,
    java: &Object<'js>,
    site: &str,
    name: &str,
    device: &str,
) -> Result<()> {
    // Both names must resolve to the same per-source pseudonym across
    // an interactive form, HTTP headers, request and field evaluations.
    let id = device.to_owned();
    java.set("androidId", Func::new(move || id.clone()))?;
    let source = Object::new(ctx.clone())?;
    source.set("key", site)?;
    source.set("bookSourceUrl", site)?;
    source.set("bookSourceName", name)?;
    ctx.globals().set("source", source)?;
    script_request::install(ctx.clone(), java.clone())?;
    script_dates::install(java)?;
    java.set("encodeURI", Func::new(encode_uri))?;
    java.set(
        "encodeURIComponent",
        Func::new(|s: String| urlencoding::encode(&s).into_owned()),
    )?;
    java.set(
        "decodeURI",
        Func::new(|s: String| urlencoding::decode(&s).unwrap_or_default().into_owned()),
    )?;
    java.set(
        "hexDecodeToString",
        Func::new(|s: String| {
            hex::decode(s)
                .ok()
                .and_then(|v| String::from_utf8(v).ok())
                .unwrap_or_default()
        }),
    )?;
    for (method, conversion) in [
        ("t2s", Conversion::TraditionalToSimplified),
        ("s2t", Conversion::SimplifiedToTraditional),
    ] {
        java.set(
            method,
            Func::new(move |s: String| conversion.text(&s).into_owned()),
        )?;
    }
    java.set("base64Encode", Func::new(|s: String| STANDARD.encode(s)))?;
    java.set(
        "base64Decode",
        Func::new(|s: String| {
            STANDARD
                .decode(s)
                .ok()
                .and_then(|v| String::from_utf8(v).ok())
                .unwrap_or_default()
        }),
    )?;
    use super::script_value::Builtin;
    static HELPERS: Builtin = Builtin::new(
        r#"
        source.getKey = () => source.key;
        source.getName = () => source.bookSourceName;
        java.md5Encode = s => java.digestHex(String(s), 'md5');
        java.md5Encode16 = s => java.md5Encode(s).slice(0, 16);
        java.decodeURIComponent = java.decodeURI;
        java.now = () => Date.now();
        java.getWebViewUA = () => "Mozilla/5.0 (Linux; Android) LegadoPlus/1.0";
        java.deviceID = java.androidId;
        java.toast = java.longToast = java.log = () => undefined;
        globalThis.Base64 = { encode: java.base64Encode, decode: java.base64Decode };
        globalThis.DigestUtil = {md5Hex: java.md5Encode};
    "#,
    );
    HELPERS.eval(ctx)
}
