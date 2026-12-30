// SPDX-License-Identifier: AGPL-3.0-only
//! Offline worker. Online responses use pipes; no URL or selector goes on the command line.
use base64::engine::general_purpose::STANDARD as BASE64;
use md5::{Digest, Md5};
use serde_json::{json, Value};
use std::{
    env,
    error::Error,
    ffi::{c_char, CString},
    fs::{self, File, OpenOptions},
    io::{Read, Seek},
    path::Path,
};
include!(concat!(env!("OUT_DIR"), "/modules.rs"));

mod dictionary;
mod folio;
mod fonts;
mod layout;
mod kindle_java_regex {
    include!(concat!(env!("KINDLE_ROOT"), "/engine/java_regex.rs"));
}
mod online;
mod search;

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

// Keep the source untouched. Only the derived EPUB supplies chapters, images
// and offsets. The original file still identifies the book on both devices.
fn convert_document(dir: &Path, format: &str, url: &str, title: &str) -> Result<File> {
    use document_import::Kind;
    let path = dir.join(format!("original.{format}"));
    let target = dir.join("book.epub");
    let mut output = OpenOptions::new()
        .read(true)
        .write(true)
        .create_new(true)
        .open(&target)?;
    if matches!(format, "fb2" | "fbz") {
        let mut input = Vec::new();
        File::open(path)?
            .take(fb2::MAX_FILE + 1)
            .read_to_end(&mut input)?;
        if input.len() as u64 > fb2::MAX_FILE {
            return Err("large FB2".into());
        }
        fb2::convert(&input, format == "fbz", &mut output, title)?;
        output.rewind()?;
        return Ok(output);
    }
    let kind = match format {
        "html" => Kind::Html,
        "docx" => Kind::Docx,
        "rtf" => Kind::Rtf,
        _ => return Err("unsupported document".into()),
    };
    if path.metadata()?.len() > document_import::MAX_FILE {
        return Err("large document".into());
    }
    let hash = url.strip_prefix("local://").ok_or("missing document id")?;
    document_import::convert(&path, output, kind, title, hash)?;
    Ok(File::open(target)?)
}

fn import(dir: &Path, format: &str, url: &str, title: &str) -> Result<()> {
    let inspected = match format {
        "pdf" | "cbz" => return folio::import(dir, format, url, title),
        "epub" => epub::inspect_import(&mut File::open(dir.join("book.epub"))?, dir, title)?,
        "mobi" | "azw3" => {
            let mut file = mobi::convert(&dir.join(format!("original.{format}")), dir)?;
            epub::inspect(&mut file, title)?
        }
        "fb2" | "fbz" | "html" | "docx" | "rtf" => {
            let mut file = convert_document(dir, format, url, title)?;
            match epub::inspect(&mut file, title)? {
                flow @ epub::Inspected::Flow(_) => flow,
                _ => return Err("expected a reflowable document".into()),
            }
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
    // Both native EPUB and converted MOBI/AZW3 have a bounded OPF reader.
    // Optional metadata must not cause a large but valid index to be rejected.
    if let Ok(Some(value)) = epub::description(&dir.join("book.epub")) {
        let intro = online::intro(&value);
        if !intro.is_empty() {
            meta["intro"] = Value::String(intro);
        }
    }
    let index = book.index_bytes()?;
    if index.len() > MAX_RESPONSE {
        return Err("large index".into());
    }
    if !fits_response(&meta)? {
        let dropped = meta.as_object_mut().and_then(|m| m.remove("intro"));
        if dropped.is_none() || !fits_response(&meta)? {
            return Err("large index".into());
        }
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
        [op, dir, filename] if op == "dictionary" => {
            if let Err(code) = dictionary::run(Path::new(dir), filename) {
                std::process::exit(code);
            }
            Ok(())
        }
        [op, dir] if op == "search" => search::run(Path::new(dir)),
        [op] if op == "online" => Ok(online::run()?),
        [op, dir, format, url, title] if op == "import" => {
            import(Path::new(dir), format, url, title)
        }
        [op, dir, format, index, width, height, crop] if op == "sheet" => folio::page(
            Path::new(dir),
            format,
            index.parse()?,
            layout::Viewport::new(width.parse()?, height.parse()?, true)?,
            crop.parse()?,
        ),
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

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    use zip::{write::SimpleFileOptions, CompressionMethod, ZipWriter};

    #[test]
    fn description_is_local_plain_text_and_does_not_change_the_reading_index() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let root = dir.path();
        let make = |description: &str| -> Result<()> {
            let mut zip = ZipWriter::new(File::create(root.join("book.epub"))?);
            let opf = format!(
                r#"<package xmlns:dc="http://purl.org/dc/elements/1.1/">
                  <metadata><dc:title>来信</dc:title>{description}</metadata>
                  <manifest><item id="a" href="a.xhtml" media-type="application/xhtml+xml"/></manifest>
                  <spine><itemref idref="a"/></spine></package>"#
            );
            let options =
                SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
            for (name, value) in [
                ("mimetype", "application/epub+zip"),
                (
                    "META-INF/container.xml",
                    r#"<container><rootfiles><rootfile full-path="story.opf"/></rootfiles></container>"#,
                ),
                ("story.opf", opf.as_str()),
                ("a.xhtml", "<html><body><p>正文。</p></body></html>"),
            ] {
                zip.start_file(name, options)?;
                zip.write_all(value.as_bytes())?;
            }
            zip.finish()?;
            import(root, "epub", "local://example", "fallback")
        };
        let meta = || -> Result<Value> {
            Ok(serde_json::from_reader(File::open(
                root.join("meta.json"),
            )?)?)
        };
        make("")?;
        assert!(meta()?.get("intro").is_none());
        let original = fs::read(root.join("epub.json"))?;
        make(
            r#"<dc:description><![CDATA[<p>简介：春&nbsp;潮</p><script>hidden</script><p>夜航</p>]]></dc:description>"#,
        )?;
        assert_eq!(meta()?["intro"], "春 潮\n夜航");
        assert_eq!(fs::read(root.join("epub.json"))?, original);
        Ok(())
    }

    #[test]
    fn introduction_is_bounded_and_preserves_unicode() {
        assert_eq!(online::intro("\u{202e}简介:\t风\u{7}\u{feff}景"), "风景");
        assert_eq!(online::intro("<iframe>hidden</iframe><style>x</style>"), "");
        assert_eq!(online::intro(&"🌊".repeat(10000)), "🌊".repeat(512));
        assert_eq!(online::intro(&"风".repeat(10000)), "风".repeat(682));
    }
}
