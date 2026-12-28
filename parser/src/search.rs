// SPDX-License-Identifier: AGPL-3.0-only
//! One read-only archive per search. The caller drives chapter order and never
//! sends a query, book text, resource path or output filename to the worker.
use crate::{epub, Result};
use std::{
    ffi::c_char,
    io::{self, Read, Write},
    path::Path,
};

const LIMIT: usize = 8 * 1024 * 1024;
extern "C" {
    fn kl_android_search(data: *const c_char, n: usize, out: *mut u8, capacity: usize) -> i32;
}

pub(super) fn run(dir: &Path) -> Result<()> {
    #[cfg(target_os = "linux")]
    unsafe {
        // Best effort on older Android kernels. This is a separate worker,
        // so reducing its priority never affects foreground rendering.
        libc::setpriority(libc::PRIO_PROCESS, 0, 10);
    }
    serve(dir, io::stdin().lock(), io::stdout().lock())
}

fn serve(dir: &Path, mut input: impl Read, mut output: impl Write) -> Result<()> {
    let mut book = epub::load(dir)?;
    let mut zip = epub::open_archive(dir)?;
    let mut data = Vec::new();
    let mut response = vec![0u8; LIMIT];
    loop {
        let mut request = [0; 4];
        if input.read(&mut request[..1])? == 0 {
            return Ok(());
        }
        input.read_exact(&mut request[1..])?;
        let spine = u32::from_be_bytes(request) as usize;
        // None keeps publisher CSS, note anchors and the original markup but
        // skips image resolution, rasterization, link maps and disk caches.
        let count = match epub::read_chapter(&mut zip, &mut book, spine, None) {
            Ok(content) => {
                data.clear();
                data.extend_from_slice(b"{\"result\":");
                serde_json::to_writer(&mut data, &content)?;
                data.extend_from_slice(b"}\0");
                // The same projector as a visible page, with an in-memory sink.
                // Both buffers live through the call; neither pointer is retained.
                let n = unsafe {
                    kl_android_search(
                        data.as_ptr().cast(),
                        data.len() - 1,
                        response.as_mut_ptr(),
                        response.len(),
                    )
                };
                usize::try_from(n).ok().filter(|&n| n <= LIMIT).unwrap_or(0)
            }
            Err(_) => 0,
        };
        // Keep the stream aligned across a damaged chapter. Do not move on
        // until the caller asks for the next spine.
        output.write_all(&(count as u32).to_be_bytes())?;
        output.write_all(&response[..count])?;
        output.flush()?;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::Engine;
    use serde_json::Value;
    use std::{
        fs::{self, File},
        io::Cursor,
    };
    use zip::{write::SimpleFileOptions, CompressionMethod, ZipWriter};

    #[test]
    fn search_and_page_share_bytes_notes_and_spans_without_search_cache() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let root = dir.path();
        let mut zip = ZipWriter::new(File::create(root.join("book.epub"))?);
        let options = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
        for (key, body) in [
            ("mimetype", "application/epub+zip"),
            (
                "META-INF/container.xml",
                r#"<container><rootfiles><rootfile full-path="story.opf"/></rootfiles></container>"#,
            ),
            (
                "story.opf",
                r#"<package><metadata><title>来信</title></metadata>
                <manifest><item id="a" href="a.xhtml" media-type="application/xhtml+xml"/>
                <item id="b" href="b.xhtml" media-type="application/xhtml+xml"/>
                <item id="img" href="photo.png" media-type="image/png"/></manifest>
                <spine><itemref idref="a"/><itemref idref="b"/></spine></package>"#,
            ),
            (
                "a.xhtml",
                r##"<html><head><style>@font-face {font-family:Book;src:url(book.ttf)}</style></head>
                <body><p>春🌊风
                吹过海峡<a id="r" href="#n" role="doc-noteref">1</a>。</p>
                <p><img src="photo.png" alt="照片"/></p>
                <aside role="doc-footnote" id="n"><p>两岸之间。<a href="#r">↩</a></p></aside></body></html>"##,
            ),
            ("b.xhtml", "<html><body><p>另一章。</p></body></html>"),
        ] {
            zip.start_file(key, options)?;
            zip.write_all(body.as_bytes())?;
        }
        zip.start_file("photo.png", options)?;
        zip.write_all(&crate::BASE64.decode("iVBORw0KGgoAAAANSUhEUgAAAAMAAAADCAIAAADZSiLoAAAADklEQVR4nGNogAEGLCwAyp4NgeMciQIAAAAASUVORK5CYII=")?)?;
        zip.finish()?;
        crate::import(root, "epub", "local://test", "fallback")?;
        let request: Vec<_> = [0u32, 99, 1, 0]
            .into_iter()
            .flat_map(u32::to_be_bytes)
            .collect();
        let mut response = vec![];
        serve(root, request.as_slice(), &mut response)?;
        let mut cursor = Cursor::new(response);
        let mut read = || -> Result<Value> {
            let mut length = [0; 4];
            cursor.read_exact(&mut length)?;
            let mut bytes = vec![0; u32::from_be_bytes(length) as usize];
            cursor.read_exact(&mut bytes)?;
            if bytes.is_empty() {
                return Ok(Value::Null);
            }
            Ok(serde_json::from_slice(&bytes)?)
        };
        let scanned = read()?;
        assert!(read()?.is_null());
        assert_eq!(read()?["text"], "另一章。");
        assert_eq!(read()?, scanned);
        for name in ["images", "fonts", "flow3-0.json", "flow3-1.json"] {
            assert!(!root.join(name).exists(), "unexpected {name}");
        }
        crate::page(root, 0, crate::layout::Viewport::new(800, 1200, false)?)?;
        let path = root.join("flow3-0.json");
        let before = fs::read(&path)?;
        let page: Value = serde_json::from_slice(&before)?;
        for key in ["text", "hidden", "notes"] {
            assert_eq!(scanned[key], page[key], "{key}");
        }
        assert_eq!(scanned["notes"][0]["text"], "1 两岸之间。");
        assert!(scanned["hidden"].as_array().unwrap().len() >= 2);
        assert_eq!(scanned["images"].as_array().unwrap().len(), 1);
        assert!(scanned["images"][0].get("file").is_none());
        for key in ["start", "end"] {
            assert_eq!(scanned["images"][0][key], page["images"][0][key]);
        }
        serve(root, request.as_slice(), io::sink())?;
        assert_eq!(fs::read(path)?, before);
        Ok(())
    }
}
