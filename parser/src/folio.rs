// SPDX-License-Identifier: AGPL-3.0-only
//! PDF and CBZ use physical pages. Only the original and an index are kept at
//! import time; page bitmaps are requested at the current viewport size.
use crate::{fits_response, layout, md5_hex, sync, Result as ReaderResult};
use serde_json::json;
use std::{
    error::Error,
    fs,
    io::{self, Read},
    path::{Path, PathBuf},
    process::{Command, Stdio},
};

include!(concat!(env!("OUT_DIR"), "/folio_shared.rs"));

fn original(dir: &Path, format: &str) -> ReaderResult<PathBuf> {
    Ok(dir.join(match format {
        "pdf" => "original.pdf",
        "cbz" => "original.cbz",
        _ => return Err("invalid page format".into()),
    }))
}

pub fn import(dir: &Path, format: &str, url: &str, fallback: &str) -> ReaderResult<()> {
    let file = original(dir, format)?;
    let info = decoder("info", &file, &[], 1024)?;
    let info = String::from_utf8_lossy(&info);
    let mut fields = info.lines();
    let count: usize = fields.next().ok_or("no pages")?.parse()?;
    if !(1..=MAX_PAGES).contains(&count) {
        return Err("invalid page count".into());
    }
    let name = title(fields.next().unwrap_or_default());
    let author = title(fields.next().unwrap_or_default());
    let chapters: Vec<_> = (0..count)
        .map(|n| {
            json!({
                "name":format!("第 {} 页",n+1), "url":format!("{url}/{n}")
            })
        })
        .collect();
    let mut navigation = Vec::new();
    if format == "pdf" {
        // A damaged outline must not make readable pages inaccessible.
        for entry in read_pdf_outline(&file, count).unwrap_or_default() {
            navigation.push(json!({"name":entry.name,"chapter":entry.chapter,
                "depth":entry.depth,"fragment":""}));
        }
    }
    let cover = format!("{}.png", md5_hex(url));
    let root = dir.join("reader/cache/covers");
    fs::create_dir_all(&root)?;
    let png = decoder("cover", &file, &[], 512 * 1024)?;
    layout::save_png(dir, &root.join(&cover), &png)?;
    let meta = json!({"chapters":chapters,"navigation":navigation,"fixedLayout":true,
        "title":if name.is_empty() {fallback} else {name}, "author":author,"cover":cover});
    if !fits_response(&meta)? {
        return Err("large page index".into());
    }
    sync::save(&dir.join("meta.json"), &meta)
}

pub fn page(
    dir: &Path,
    format: &str,
    index: usize,
    v: layout::Viewport,
    crop: bool,
) -> ReaderResult<()> {
    if index >= MAX_PAGES {
        return Err("invalid page".into());
    }
    let file = original(dir, format)?;
    let name = format!("fxl-sheet-{index}-{}-{}-{}", v.width, v.height, crop as u8);
    layout::cached(dir, &name, |image| {
        let args = [index, v.width, v.height, 0, crop as usize, 0, 0].map(|n| n.to_string());
        let bytes = decoder("render", &file, &args, 20 * 1024 * 1024)?;
        let end = bytes
            .iter()
            .take(32)
            .position(|&b| b == b'\n')
            .ok_or("page bounds")?;
        let (w, h) = std::str::from_utf8(&bytes[..end])?
            .split_once(' ')
            .ok_or("invalid bounds")?;
        let (w, h) = (w.parse::<usize>()?, h.parse::<usize>()?);
        if w == 0 || h == 0 || w > v.width + 1 || h > v.height + 1 {
            return Err("invalid page dimensions".into());
        }
        layout::save_png(dir, image, &bytes[end + 1..])?;
        Ok(
            json!({"text":"\u{fffc}","fixed":true,"first":index,"last":index,"left":index,
            "contentWidth":w.min(v.width),"contentHeight":h.min(v.height),
            "images":[{"start":0,"end":3,"file":image,"width":v.width,"height":v.height}]}),
        )
    })
}
