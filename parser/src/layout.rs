// SPDX-License-Identifier: AGPL-3.0-only
use crate::{
    epub,
    fixed_epub::{Index, Media, Page, View},
    md5_hex, Result as ReaderResult,
};
use serde_json::{json, Value};
use std::{
    env, fs,
    io::{self, Read, Write},
    path::{Path, PathBuf},
    process::{Command, Stdio},
};

pub struct Viewport {
    pub width: usize,
    pub height: usize,
    pub single: bool,
}
include!(concat!(env!("OUT_DIR"), "/epub_links.rs"));

impl Viewport {
    pub fn new(width: usize, height: usize, single: bool) -> ReaderResult<Self> {
        if !(1..=4096).contains(&width)
            || !(1..=4096).contains(&height)
            || width * height > 1986 * 2648
        {
            return Err("invalid viewport".into());
        }
        Ok(Self {
            width,
            height,
            single,
        })
    }
    fn dimensions(&self) -> [String; 6] {
        [self.width, self.height, 0, 0, 0, 0].map(|n| n.to_string())
    }
}

// No shell, environment, URL or arbitrary path from the EPUB. The decoder
// opens ZIP members only. Its CPU/address-space limits also apply to SVGs.
fn render(dir: &Path, args: &[String], links: bool, dest: &Path) -> ReaderResult<Vec<u8>> {
    let mut child = Command::new(env::current_exe()?.with_file_name("libpluspages.so"))
        .env_clear()
        .arg(if links {
            "epub-render-links"
        } else {
            "epub-cover"
        })
        .arg(dir.join("book.epub"))
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .spawn()?;
    let limit = 20 * 1024 * 1024;
    let mut bytes = Vec::new();
    let result = child
        .stdout
        .take()
        .ok_or("decoder output")?
        .take(limit + 1)
        .read_to_end(&mut bytes);
    let ok = child.wait()?.success();
    if !ok || result? as u64 > limit {
        return Err("page decoder failed".into());
    }
    let offset = if links {
        if bytes.first() == Some(&b'\n') {
            1
        } else {
            bytes[..bytes.len().min(EPUB_LINK_HEADER)]
                .windows(2)
                .position(|x| x == b"\n\n")
                .ok_or("invalid link table")?
                + 2
        }
    } else {
        0
    };
    save_png(dir, dest, &bytes[offset..])?;
    bytes.truncate(offset);
    Ok(bytes)
}

pub fn save_png(dir: &Path, dest: &Path, png: &[u8]) -> ReaderResult<()> {
    if !png.starts_with(b"\x89PNG\r\n\x1a\n") || !png.ends_with(b"IEND\xaeB\x60\x82") {
        return Err("invalid page raster".into());
    }
    let mut tmp = tempfile::NamedTempFile::new_in(dir)?;
    tmp.write_all(png)?;
    tmp.persist(dest)?;
    Ok(())
}

pub fn fixed(
    dir: &Path,
    meta: &mut Value,
    book: &epub::Publication,
    spine: usize,
    v: Viewport,
) -> ReaderResult<()> {
    let mut index = Index {
        rtl: book.rtl(),
        pages: serde_json::from_value(meta["fixed"].take())?,
        comic: None,
        linked_wrappers: true,
    };
    let extra = spine >= book.chapters.len();
    if !extra {
        index.pages.truncate(book.chapters.len());
    }
    let page = index
        .pages
        .get(spine)
        .and_then(Option::as_ref)
        .ok_or("missing fixed page")?;
    let view = if extra || v.single {
        View::single(spine, page)
    } else {
        index
            .view(spine, v.width > v.height)
            .ok_or("missing spread")?
    };
    let args = view.arguments(v.dimensions());
    let spread = args[0] == "spread";
    let members = view.members();
    let (first, last) = (view.first, view.last);
    let pair = first != last;
    let left = members[0]
        .as_ref()
        .map(|_| if pair && index.rtl { last } else { first });
    let right = members[1]
        .as_ref()
        .map(|_| if pair && !index.rtl { last } else { first });
    // Both leaves of a spread share the raster and its original link geometry.
    let name = format!("fxl-v3-{first}-{}-{}-{}", v.width, v.height, spread as u8);
    cached(dir, &name, |image| {
        let rows = render(dir, &args, true, image)?;
        let hotspots = epub_links(&rows, book, &members, &v);
        Ok(json!({"text":"\u{fffc}","fixed":true,"rtl":index.rtl,
            "first":first,"last":last,"spread":spread,"left":left,"right":right,"hotspots":hotspots,
            "images":[{"start":0,"end":3,"file":image,"width":v.width,"height":v.height}]}))
    })
}

pub fn cached(
    dir: &Path,
    name: &str,
    draw: impl FnOnce(&Path) -> ReaderResult<Value>,
) -> ReaderResult<()> {
    let root = dir.join("images");
    fs::create_dir_all(&root)?;
    let image = root.join(format!("{name}.png"));
    let target = root.join(format!("{name}.json"));
    if !image.is_file() || !target.is_file() {
        let result = draw(&image)?;
        let mut tmp = tempfile::NamedTempFile::new_in(dir)?;
        serde_json::to_writer(&mut tmp, &result)?;
        tmp.persist(&target)?;
        prune(&root, &image)?;
    }
    // One small response, not an unbounded cache keyed by every window size.
    let mut tmp = tempfile::NamedTempFile::new_in(dir)?;
    io::copy(&mut fs::File::open(target)?, &mut tmp)?;
    tmp.persist(dir.join("viewport.json"))?;
    Ok(())
}

fn prune(root: &Path, keep: &Path) -> ReaderResult<()> {
    let mut pages = Vec::new();
    for entry in fs::read_dir(root)?.flatten() {
        let name = entry.file_name();
        let name = name.to_string_lossy();
        if name.starts_with("fxl-") && name.ends_with(".png") && entry.path() != keep {
            if let Ok(info) = entry.metadata() {
                pages.push((info.modified().ok(), entry.path(), info.len()));
            }
        }
    }
    pages.sort_unstable_by(|a, b| b.0.cmp(&a.0));
    let mut bytes = keep.metadata()?.len();
    for (i, (_, file, len)) in pages.into_iter().enumerate() {
        bytes += len;
        if i >= 7 || bytes > 36 * 1024 * 1024 {
            let _ = fs::remove_file(file.with_extension("json"));
            let _ = fs::remove_file(file);
        }
    }
    Ok(())
}

// Bound additional work for reflowable <img src="...svg">. Never turn
// missing artwork into a failed chapter or change a single source offset.
pub fn illustration(dir: &Path, path: &str, budget: usize) -> Option<PathBuf> {
    let side = budget.isqrt().min(1536);
    let output = dir
        .join("images")
        .join(format!("svg-v3-{side}-{}.png", md5_hex(path)));
    if !output.is_file() {
        fs::create_dir_all(output.parent()?).ok()?;
        let page = Page::cover(path, Media::Svg);
        let args =
            View::single(0, &page).arguments([side, side, 0, 0, 0, 0].map(|n| n.to_string()));
        render(dir, &args, false, &output).ok()?;
    }
    Some(output)
}
