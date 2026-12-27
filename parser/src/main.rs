// SPDX-License-Identifier: AGPL-3.0-only
//! Isolated, offline publication worker. The app owns the input directory;
//! the only arguments crossing the process boundary are local identifiers.
use base64::engine::general_purpose::STANDARD as BASE64;
use md5::{Digest, Md5};
use serde_json::{json, Value};
use std::{
    env,
    error::Error,
    ffi::{c_char, CString},
    fs::{self, File},
    path::Path,
};
include!(concat!(env!("OUT_DIR"), "/modules.rs"));

mod fonts;
mod layout;

const MAX_RESPONSE: usize = 4 * 1024 * 1024;
type Result<T> = std::result::Result<T, Box<dyn Error>>;
fn fits_response(value: &Value) -> Result<bool> {
    Ok(serde_json::to_vec(value)?.len() + 24 <= MAX_RESPONSE)
}
fn md5_hex(input: &str) -> String {
    format!("{:x}", Md5::digest(input))
}
mod sync {
    pub fn save(path: &std::path::Path, value: &impl serde::Serialize) -> super::Result<()> {
        Ok(std::fs::write(path, serde_json::to_vec(value)?)?)
    }
}

extern "C" {
    fn kl_android_project(
        data: *const c_char,
        n: usize,
        title: *const c_char,
        dest: *const c_char,
    ) -> i32;
}

fn import(dir: &Path, format: &str, url: &str, title: &str) -> Result<()> {
    let inspected = match format {
        "epub" => epub::inspect_import(&mut File::open(dir.join("book.epub"))?, dir, title)?,
        "mobi" | "azw3" => {
            let mut file = mobi::convert(&dir.join(format!("original.{format}")), dir)?;
            epub::inspect(&mut file, title)?
        }
        _ => return Err("unsupported format".into()),
    };
    let (mut book, fixed) = match inspected {
        epub::Inspected::Flow(b) => (b, None),
        epub::Inspected::Fixed(b, f, _) => (b, Some(f)),
    };
    let mut meta = epub::toc(&book, url);
    meta["title"] = json!(book.title);
    meta["author"] = json!(book.author);
    meta["cover"] = json!(epub::cover_file(dir, dir, &book, url));
    let mut pages = fixed
        .map(|f| serde_json::to_value(f.pages))
        .transpose()?
        .unwrap_or(json!([]));
    for index in book.chapters.len().. {
        let Some(extra) = book.supplemental(index) else {
            break;
        };
        if let Some(ref page) = extra.page {
            let items = pages.as_array_mut().ok_or("invalid fixed index")?;
            items.resize(index, Value::Null);
            items.push(serde_json::to_value(page)?);
        }
    }
    if pages.as_array().is_some_and(|a| !a.is_empty()) {
        meta["fixed"] = pages;
    }
    let index = book.index_bytes()?;
    if index.len() > MAX_RESPONSE || !fits_response(&meta)? {
        return Err("large index".into());
    }
    fs::write(dir.join("epub.json"), index)?;
    sync::save(&dir.join("meta.json"), &meta)?;
    Ok(())
}

fn page(dir: &Path, index: usize, view: layout::Viewport) -> Result<()> {
    let mut meta: Value = serde_json::from_reader(File::open(dir.join("meta.json"))?)?;
    let chapter = &meta["chapters"][index];
    let title = CString::new(chapter["name"].as_str().ok_or("missing chapter")?)?;
    let spine: usize = chapter["url"]
        .as_str()
        .ok_or("missing spine")?
        .rsplit('/')
        .next()
        .unwrap()
        .parse()?;
    let book = epub::load(dir)?;
    if !meta["fixed"][spine].is_null() {
        return layout::fixed(dir, &mut meta, &book, spine, view);
    }
    let target = dir.join(format!("flow3-{index}.json"));
    let origin = book
        .origin_path(spine)
        .ok_or("missing chapter path")?
        .to_owned();
    let content = epub::content(dir, book, spine)?;
    let faces = fonts::prepare(dir, &origin, &content);
    let data = serde_json::to_string(&json!({"result":content}))?;
    let data = CString::new(data)?;
    let dest = CString::new(target.as_os_str().as_encoded_bytes())?;
    // The C parser consumes the buffers synchronously without retaining them.
    if unsafe {
        kl_android_project(
            data.as_ptr(),
            data.as_bytes().len(),
            title.as_ptr(),
            dest.as_ptr(),
        )
    } != 0
    {
        return Err("invalid chapter".into());
    }
    faces.attach(&target);
    Ok(())
}

fn run() -> Result<()> {
    let args: Vec<_> = env::args().skip(1).collect();
    match args.as_slice() {
        [op, dir, format, url, title] if op == "import" => {
            import(Path::new(dir), format, url, title)
        }
        [op, dir, index, width, height, single] if op == "page" => page(
            Path::new(dir),
            index.parse()?,
            layout::Viewport::new(width.parse()?, height.parse()?, single.parse()?)?,
        ),
        _ => Err("invalid command".into()),
    }
}

fn main() {
    if let Err(error) = run() {
        eprintln!("reader: {error}");
        std::process::exit(1)
    }
}
