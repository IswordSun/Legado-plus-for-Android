// SPDX-License-Identifier: AGPL-3.0-only
//! Resolve @font-face inside one EPUB. The native reader still owns selectors,
//! the CSS cascade, prose-family suppression and all source byte coordinates.
use crate::font_face::{self, sfnt, Face, FIRST, MAX_FACES, MAX_FONT};
use crate::{epub, md5_hex, Result, BASE64};
use base64::Engine;
use scraper::{Html, Selector};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    cell::RefCell,
    collections::HashSet,
    ffi::{c_char, CStr},
    fs,
    io::{Read, Seek, Write},
    path::{Path, PathBuf},
};
use zip::ZipArchive;

const MAX_BOOK: usize = 64 << 20;
const MAX_SHEET: usize = 96 << 10;
const MAX_PAGE: usize = 8 << 20;

thread_local! {
    static NAMES: RefCell<Vec<String>> = const {RefCell::new(Vec::new())};
}

// Called synchronously during kl_android_project. Input is the native
// parser's NUL-terminated family token (at most 127 bytes).
#[no_mangle]
unsafe extern "C" fn kl_android_font_family(name: *const c_char) -> i32 {
    if name.is_null() {
        return -1;
    }
    let name = unsafe { CStr::from_ptr(name) }.to_bytes();
    NAMES.with_borrow(|names| {
        names
            .iter()
            .position(|s| s.as_bytes().eq_ignore_ascii_case(name))
            .map_or(-1, |n| i32::from(FIRST) + n as i32)
    })
}

pub(super) struct Faces {
    root: PathBuf,
    faces: Vec<Face>,
}

fn declarations(css: &str, origin: &str, faces: &mut Vec<Face>) {
    NAMES.with_borrow_mut(|names| font_face::declarations(css, origin, names, faces));
}

fn has_face(text: &str) -> bool {
    text.as_bytes()
        .windows(10)
        .any(|s| s.eq_ignore_ascii_case(b"@font-face"))
}

pub(super) fn prepare(dir: &Path, origin: &str, content: &Value) -> Faces {
    NAMES.with_borrow_mut(Vec::clear);
    let mut result = Faces {
        root: dir.to_owned(),
        faces: Vec::new(),
    };
    let publisher = content["publisherCss"].as_str().unwrap_or_default();
    let Some(body) = content["bodyBase64"].as_str() else {
        return result;
    };
    let Ok(decoded) = BASE64.decode(body) else {
        return result;
    };
    let Ok(html) = std::str::from_utf8(&decoded) else {
        return result;
    };
    let linked = has_face(publisher);
    if origin.is_empty() || (!linked && !has_face(html)) {
        return result;
    }
    let doc = Html::parse_document(html);
    if linked {
        // URLs in linked sheets are relative to the sheet, not the chapter.
        // Only consider sheets already accepted by the Kindle worker.
        if let Ok(mut archive) = epub::open_archive(dir) {
            let mut seen = HashSet::new();
            let mut left = MAX_SHEET;
            let links = Selector::parse("link[rel][href]").expect("fixed selector");
            for node in doc
                .select(&links)
                .filter(|node| epub::has_token(*node, "rel", &["stylesheet"]))
                .take(32)
            {
                let Some((path, fragment)) =
                    epub::reference(origin, node.attr("href").unwrap_or_default())
                else {
                    continue;
                };
                if !fragment.is_empty() || !seen.insert(path.clone()) {
                    continue;
                }
                let Ok(css) = epub::text_member(&mut archive, &path, left) else {
                    continue;
                };
                left -= css.len();
                let css = css.trim_start_matches('\u{feff}');
                if !css.is_empty() && publisher.contains(css) {
                    declarations(css, &path, &mut result.faces);
                }
                if left == 0 || result.faces.len() == MAX_FACES {
                    break;
                }
            }
        }
    }
    let mut left = MAX_SHEET;
    for style in doc
        .select(&Selector::parse("style").expect("fixed selector"))
        .take(32)
    {
        let text = style.text().collect::<String>();
        if text.len() > left {
            break;
        }
        left -= text.len();
        declarations(&text, origin, &mut result.faces);
    }
    result
}

struct Storage {
    dir: PathBuf,
    files: usize,
    remaining: usize,
    reads: usize,
}

impl Storage {
    fn new(root: &Path) -> Result<Self> {
        if !root.symlink_metadata()?.is_dir() {
            return Err("invalid publication directory".into());
        }
        let dir = root.join("fonts");
        if !dir.exists() {
            fs::create_dir(&dir)?;
        }
        if !dir.symlink_metadata()?.is_dir() {
            return Err("invalid font directory".into());
        }
        let mut storage = Self {
            dir,
            files: 0,
            remaining: MAX_BOOK,
            reads: MAX_BOOK,
        };
        for item in fs::read_dir(&storage.dir)? {
            let meta = item?.metadata()?;
            if !meta.is_file() || storage.files >= 64 || meta.len() > storage.remaining as u64 {
                return Err("invalid font cache".into());
            }
            storage.remaining -= meta.len() as usize;
            storage.files += 1;
        }
        Ok(storage)
    }

    fn cache<R: Read + Seek>(&mut self, zip: &mut ZipArchive<R>, path: &str) -> Result<String> {
        // No author-supplied path component is ever used as a local name.
        let name = format!("{}.font", md5_hex(path));
        let file = self.dir.join(&name);
        if let Ok(meta) = file.symlink_metadata() {
            if meta.is_file() && (12..=MAX_FONT as u64).contains(&meta.len()) {
                return Ok(name);
            }
            return Err("invalid cached font".into());
        }
        let limit = MAX_FONT.min(self.remaining).min(self.reads);
        let size = zip.by_name(path)?.size();
        if self.files >= 64 || size < 12 || size > limit as u64 {
            return Err("font over limit".into());
        }
        self.reads -= size as usize;
        // The budget also applies to corrupt ZIP entries whose expanded size
        // differs from the central directory's advertised length.
        let bytes = epub::member(zip, path, size as usize)?;
        if !sfnt(&bytes) {
            return Err("unsupported font".into());
        }
        let mut tmp = tempfile::NamedTempFile::new_in(&self.dir)?;
        tmp.write_all(&bytes)?;
        tmp.persist_noclobber(&file)?;
        self.files += 1;
        self.remaining -= bytes.len();
        Ok(name)
    }
}

#[derive(Deserialize)]
struct Selection {
    styles: Vec<Run>,
}
#[derive(Deserialize)]
struct Run {
    family: u8,
}

impl Faces {
    // Pages remain readable even if every candidate font fails validation.
    pub(super) fn attach(self, target: &Path) {
        NAMES.with_borrow_mut(Vec::clear);
        if !self.faces.is_empty() {
            let _ = self.write(target);
        }
    }

    fn write(self, target: &Path) -> Result<()> {
        let mut page = fs::read(target)?;
        let selected: Selection = serde_json::from_slice(&page)?;
        let used: HashSet<_> = selected
            .styles
            .into_iter()
            .filter_map(|r| (r.family >= FIRST).then_some(r.family))
            .collect();
        if used.is_empty() {
            return Ok(());
        }
        let mut zip = epub::open_archive(&self.root)?;
        let mut storage = Storage::new(&self.root)?;
        let mut fonts = Vec::new();
        for f in self.faces {
            if !used.contains(&f.family) {
                continue;
            }
            if let Some(name) = f
                .sources
                .iter()
                .find_map(|path| storage.cache(&mut zip, path).ok())
            {
                fonts.push(
                    json!({"family":f.family,"weight":f.weight,"italic":f.italic,"file":name}),
                );
            }
        }
        if fonts.is_empty() || page.pop() != Some(b'}') {
            return Ok(());
        }
        page.extend_from_slice(b",\"fonts\":");
        serde_json::to_writer(&mut page, &fonts)?;
        page.push(b'}');
        if page.len() <= MAX_PAGE {
            let mut tmp = tempfile::NamedTempFile::new_in(&self.root)?;
            tmp.write_all(&page)?;
            tmp.persist(target)?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn local_faces_and_style_variants_only() {
        let mut faces = Vec::new();
        declarations(
            r#"/*@font-face{font-family:h;src:url(x.ttf)}*/
            @font-face {font-family:"甲 乙";src:local("X"),url("https://x/x.ttf"),url('../fonts/a%20b.otf') format('opentype');}
            @font-face {font-family:甲 乙; src:url(../bold.ttf);font-weight:700;font-style:italic}
            @font-face {font-family:bad;src:url(../../../outside.ttf),url(//example.test/no.ttf)}
        "#,
            "OPS/css/book.css",
            &mut faces,
        );
        assert_eq!(faces.len(), 2);
        assert_eq!(faces[0].sources, ["OPS/fonts/a b.otf"]);
        assert_eq!(faces[1].family, faces[0].family);
        assert!(faces[1].italic && faces[1].weight == 700);
        assert_eq!(faces[1].sources, ["OPS/bold.ttf"]);
    }

    #[test]
    fn malformed_directory_is_rejected() {
        let mut data = [0u8; 28];
        data[1] = 1;
        data[5] = 1;
        data[20..24].copy_from_slice(&u32::MAX.to_be_bytes());
        assert!(!sfnt(&data));
        assert!(!sfnt(b"wOF2"));
    }

    #[test]
    fn repeated_regular_declarations_do_not_hide_bold() {
        let repeated = "@font-face{font-family:signal;src:url(a.ttf)}".repeat(MAX_FACES + 1);
        let mut faces = Vec::new();
        declarations(
            &(repeated + "@font-face{font-family:Signal;src:url(b.ttf);font-weight:bold}"),
            "style.css",
            &mut faces,
        );
        assert_eq!(faces.len(), 2);
        assert_eq!(faces[0].family, faces[1].family);
        assert_eq!(faces[1].weight, 700);
    }

    #[cfg(unix)]
    #[test]
    fn cache_directory_cannot_escape_the_publication() {
        use std::os::unix::fs::symlink;
        let sandbox = tempfile::tempdir().unwrap();
        let root = sandbox.path().join("book.publication");
        let elsewhere = sandbox.path().join("other");
        fs::create_dir(&elsewhere).unwrap();
        symlink(&elsewhere, &root).unwrap();
        assert!(Storage::new(&root).is_err());
        fs::remove_file(&root).unwrap();
        fs::create_dir(&root).unwrap();
        symlink(&elsewhere, root.join("fonts")).unwrap();
        assert!(Storage::new(&root).is_err());
        assert!(fs::read_dir(&elsewhere).unwrap().next().is_none());
    }
}
