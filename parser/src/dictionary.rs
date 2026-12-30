// SPDX-License-Identifier: AGPL-3.0-only
//! One dictionary in a private staging directory. No Android catalog state,
//! source URI or path outside this directory is needed by the worker.
#[path = "../shared/engine/reading_formats.rs"]
mod reading_formats;

use crate::Result;
use flate2::read::MultiGzDecoder;
use serde_json::json;
use std::fs::{self, File};
use std::hash::{DefaultHasher, Hash, Hasher};
use std::io::{self, BufRead, BufReader, BufWriter, Read, Seek, Write};
use std::os::unix::fs::{FileExt, OpenOptionsExt};
use std::path::Path;
use tempfile::NamedTempFile;

// Exit codes shared with Android. Never print file names or raw parser errors.
const MISSING: i32 = 2;
const LIMIT: i32 = 3;
const DAMAGED: i32 = 4;

#[derive(Debug)]
enum ImportError {
    MissingSynonyms,
    InvalidSynonyms,
    EntryLimit,
    Integrity,
}
impl std::fmt::Display for ImportError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}
impl std::error::Error for ImportError {}

include!(concat!(env!("OUT_DIR"), "/dictionary_builder.rs"));

fn open(path: &Path) -> Result<File> {
    // Applies equally to .ifo, .idx[.gz], .dict[.dz] and .syn. Check the
    // opened file itself; refuse symlinks and never block on special files.
    let file = File::options()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    let meta = file.metadata()?;
    if !meta.is_file() {
        return Err(ImportError::Integrity.into());
    }
    let header = path
        .extension()
        .and_then(|s| s.to_str())
        .is_some_and(|s| s.eq_ignore_ascii_case("ifo"));
    if meta.len() > if header { 65536 } else { MAX_BYTES } {
        return Err(ImportError::EntryLimit.into());
    }
    Ok(file)
}

fn build(dir: &Path, filename: &str) -> Result<()> {
    let name = Path::new(filename);
    if name.file_name() != Some(name.as_os_str())
        || filename.starts_with('.')
        || filename.contains('\\')
        || filename.chars().any(char::is_control)
        || !dir.symlink_metadata()?.is_dir()
    {
        return Err(ImportError::Integrity.into());
    }
    let source = dir.join(name);
    let ext = name
        .extension()
        .and_then(|s| s.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    if filename == "source.kld" {
        let mut file = File::options()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(&source)?;
        if !file.metadata()?.is_file() {
            return Err(ImportError::Integrity.into());
        }
        let count = reading_formats::check_dictionary(&mut file)?;
        let mut meta = NamedTempFile::new_in(dir)?;
        serde_json::to_writer(&mut meta, &json!({"name":"","count":count,"skipped":0}))?;
        meta.as_file().sync_all()?;
        // Android may reject hard links even inside the app's own directory.
        // Reserve a new name, then move the validated file without copying it.
        let output = dir.join("dictionary.kld");
        File::create_new(&output)?;
        if let Err(err) = fs::rename(&source, &output) {
            let _ = fs::remove_file(output);
            return Err(err.into());
        }
        if let Err(err) = meta.persist_noclobber(dir.join("dictionary.json")) {
            let _ = fs::remove_file(output);
            return Err(err.into());
        }
        return Ok(());
    }
    let mut staged = NamedTempFile::new_in(dir)?;
    staged.write_all(&[0; 12])?;
    let mut builder = Builder {
        writer: BufWriter::with_capacity(64 * 1024, staged.as_file_mut()),
        offsets: vec![],
        index_sum: 0,
        end: 12,
        skipped: 0,
    };
    let title = match ext.as_str() {
        "ifo" => builder.stardict(&source, dir)?,
        "tsv" | "tab" | "txt" | "u8" => {
            builder.text(&source)?;
            String::new()
        }
        _ => return Err(ImportError::Integrity.into()),
    };
    // finish flushes and verifies the complete sorted lookup table in situ.
    let (count, skipped) = builder.finish()?;
    let title = clip(&title, 120).replace(char::is_control, " ");
    let mut meta = NamedTempFile::new_in(dir)?;
    serde_json::to_writer(
        &mut meta,
        &json!({"name":title,"count":count,"skipped":skipped}),
    )?;
    meta.as_file().sync_all()?;
    let output = dir.join("dictionary.kld");
    staged.persist_noclobber(&output)?;
    if let Err(err) = meta.persist_noclobber(dir.join("dictionary.json")) {
        let _ = fs::remove_file(output);
        return Err(err.into());
    }
    Ok(())
}

pub(super) fn run(dir: &Path, filename: &str) -> std::result::Result<(), i32> {
    build(dir, filename).map_err(|err| {
        if let Some(reason) = err.downcast_ref::<ImportError>() {
            return match reason {
                ImportError::MissingSynonyms => MISSING,
                ImportError::EntryLimit => LIMIT,
                ImportError::InvalidSynonyms | ImportError::Integrity => DAMAGED,
            };
        }
        if err
            .downcast_ref::<io::Error>()
            .is_some_and(|e| e.kind() == io::ErrorKind::NotFound)
        {
            return MISSING;
        }
        // The shared builder still reports these byte budgets as string errors.
        match err.to_string().as_str() {
            "entry too large" | "dictionary exceeds limit" | "StarDict data too large" => LIMIT,
            _ => DAMAGED,
        }
    })
}

#[cfg(test)]
mod import_tests {
    use super::*;
    use flate2::{write::GzEncoder, Compression};
    use std::os::unix::fs::symlink;
    use tempfile::tempdir;

    fn check(root: &Path, title: &str, skipped: usize, rows: &[&str]) -> Result<()> {
        let data = fs::read(root.join("dictionary.kld"))?;
        let meta: serde_json::Value =
            serde_json::from_slice(&fs::read(root.join("dictionary.json"))?)?;
        assert_eq!(
            meta,
            json!({"name":title,"count":rows.len(),"skipped":skipped})
        );
        // Build the expected on-disk representation independently, including
        // the FNV-1a table and byte offsets used by native lookup.
        let mut bytes = b"KLD1".to_vec();
        bytes.extend(((12 + rows.iter().map(|s| s.len()).sum::<usize>()) as u32).to_le_bytes());
        bytes.extend((rows.len() as u32).to_le_bytes());
        let mut index = vec![];
        for row in rows {
            let (word, _) = row.split_once('\t').unwrap();
            let mut hash = 0xcbf29ce484222325u64;
            for b in word.bytes() {
                hash ^= u64::from(b);
                hash = hash.wrapping_mul(0x100000001b3);
            }
            index.push((hash, bytes.len() as u32, row.len() as u32));
            bytes.extend(row.as_bytes());
        }
        index.sort();
        for (hash, start, len) in index {
            bytes.extend(hash.to_le_bytes());
            bytes.extend(start.to_le_bytes());
            bytes.extend(len.to_le_bytes());
        }
        assert_eq!(data, bytes);
        Ok(())
    }

    #[test]
    fn cloud_dictionary_checks_the_index_before_installing() -> Result<()> {
        let origin = tempdir()?;
        fs::write(origin.path().join("words.tsv"), "blue\t蓝色\nsea\t海洋\n")?;
        assert_eq!(run(origin.path(), "words.tsv"), Ok(()));
        let bytes = fs::read(origin.path().join("dictionary.kld"))?;
        let received = tempdir()?;
        let root = received.path();
        let incoming = root.join("source.kld");
        for i in [0, 4, 8, 12, bytes.len() - 32, bytes.len() - 8, bytes.len() - 1] {
            let mut damaged = bytes.clone();
            damaged[i] ^= 1;
            fs::write(&incoming, damaged)?;
            assert_eq!(run(root, "source.kld"), Err(DAMAGED));
            assert!(!root.join("dictionary.kld").exists());
            assert!(!root.join("dictionary.json").exists());
        }
        fs::write(&incoming, &bytes)?;
        assert_eq!(run(root, "source.kld"), Ok(()));
        check(root, "", 0, &["blue\t蓝色", "sea\t海洋"])?;
        // Repeated installation cannot replace a live dictionary.
        fs::write(&incoming, &bytes)?;
        assert!(run(root, "source.kld").is_err());
        assert_eq!(fs::read(root.join("dictionary.kld"))?, bytes);
        Ok(())
    }

    #[test]
    fn tsv_and_cedict_keep_all_senses_and_both_forms() -> Result<()> {
        for ext in ["TSV", "tab", "txt", "u8"] {
            let dir = tempdir()?;
            let root = dir.path();
            let file = format!("汉语.{ext}");
            fs::write(root.join(&file), "\u{feff}# UTF-8\nSea\t海\\n海洋\r\n坏行\nSEA\t海面\n辭典 词典 [ci2 dian3] /dictionary/lexicon/\n")?;
            assert_eq!(run(root, &file), Ok(()));
            check(
                root,
                "",
                1,
                &[
                    "sea\t海\n海洋",
                    "sea\t海面",
                    "词典\t[ci2 dian3]\ndictionary · lexicon",
                    "辭典\t[ci2 dian3]\ndictionary · lexicon",
                ],
            )?;
        }
        Ok(())
    }

    fn compressed(body: &[u8]) -> io::Result<Vec<u8>> {
        let mut encoder = GzEncoder::new(Vec::new(), Compression::fast());
        encoder.write_all(body)?;
        encoder.finish()
    }

    const IFO: &str = "StarDict's dict ifo file\nversion=3.0.0\n";
    #[test]
    fn stardict_offsets_out_of_order_gzip_and_original_syn_ordinals() -> Result<()> {
        for bits in [32, 64] {
            let dir = tempdir()?;
            let root = dir.path();
            fs::write(root.join("a.ifo"),format!("{IFO}bookname=航海\nsametypesequence=th\nidxoffsetbits={bits}\nwordcount=3\nsynwordcount=4\n"))?;
            let first = "A\0<b>光</b>";
            let second = "B\0<i>灯</i>";
            let body = format!("{second}{first}");
            let mut idx = vec![];
            for (key, start, len) in [
                ("x".repeat(81), 0, second.len()),
                ("Light".into(), second.len(), first.len()),
                ("Torch".into(), 0, second.len()),
            ] {
                idx.extend(key.as_bytes());
                idx.push(0);
                if bits == 64 {
                    idx.extend(0u32.to_be_bytes());
                }
                idx.extend((start as u32).to_be_bytes());
                idx.extend((len as u32).to_be_bytes());
            }
            if bits == 64 {
                fs::write(root.join("a.idx.gz"), compressed(&idx)?)?;
                let mut dz = compressed(second.as_bytes())?;
                dz.extend(compressed(first.as_bytes())?);
                fs::write(root.join("a.dict.dz"), dz)?;
            } else {
                fs::write(root.join("a.idx"), idx)?;
                fs::write(root.join("a.dict"), body)?;
            }
            let mut syn = vec![];
            for (key, ordinal) in [("discard", 0u32), ("LIGHT", 1), ("lamp", 1), ("lamp", 2)] {
                syn.extend(key.as_bytes());
                syn.push(0);
                syn.extend(ordinal.to_be_bytes());
            }
            fs::write(root.join("a.syn"), syn)?;
            assert_eq!(run(root, "a.ifo"), Ok(()));
            check(
                root,
                "航海",
                2,
                &["light\tA\n光", "torch\tB\n灯", "lamp\tA\n光", "lamp\tB\n灯"],
            )?;
        }
        Ok(())
    }

    #[test]
    fn invalid_data_is_never_published() -> Result<()> {
        let dir = tempdir()?;
        let root = dir.path();
        let fails = |file, code| {
            assert_eq!(run(root, file), Err(code));
            assert!(!root.join("dictionary.kld").exists());
            assert!(!root.join("dictionary.json").exists());
        };
        let ifo = root.join("a.ifo");
        fs::write(&ifo, format!("{IFO}wordcount=500000\nsynwordcount=1\n"))?;
        fails("a.ifo", LIMIT);
        fs::write(
            &ifo,
            format!("{IFO}sametypesequence=m\nwordcount=1\nsynwordcount=1\nidxoffsetbits=64\n"),
        )?;
        fails("a.ifo", MISSING);
        fs::write(root.join("a.syn"), b"alias\0\0\0\0\x01")?;
        fails("a.ifo", MISSING);
        let mut idx = b"term\0\0\0\0\0\0\0\0\0\0\0\0\x04".to_vec();
        fs::write(root.join("a.idx"), &idx)?;
        fails("a.ifo", MISSING);
        fs::write(root.join("a.dict.dz"), b"bad gzip")?;
        fails("a.ifo", DAMAGED);
        fs::write(root.join("a.dict.dz"), compressed(b"word")?)?;
        fails("a.ifo", DAMAGED); // alias points beyond the one headword
        fs::write(root.join("a.syn"), b"alias\0\0\0\0\0")?;
        idx[8] = 1; // offset 1<<32 must not truncate to a valid offset
        fs::write(root.join("a.idx"), idx)?;
        fails("a.ifo", DAMAGED);
        fs::write(root.join("a.txt"), b"valid\tentry\n\xff")?;
        fails("a.txt", DAMAGED);
        fs::write(root.join("a.txt"), vec![b'a'; MAX_LINE + 1])?;
        fails("a.txt", LIMIT);
        Ok(())
    }

    #[test]
    fn refuses_path_escape_symlinks_and_preexisting_outputs() -> Result<()> {
        let dir = tempdir()?;
        let root = dir.path().join("private");
        fs::create_dir(&root)?;
        let outside = dir.path().join("outside.tsv");
        fs::write(&outside, "outside\tdata\n")?;
        symlink(&outside, root.join("link.tsv"))?;
        for file in [
            "../outside.tsv",
            outside.to_str().unwrap(),
            "link.tsv",
            "..\\outside.tsv",
            ".hidden.txt",
            "unsupported.json",
        ] {
            assert_eq!(run(&root, file), Err(DAMAGED));
        }
        fs::write(
            root.join("a.ifo"),
            format!("{IFO}wordcount=1\nsametypesequence=m\n"),
        )?;
        symlink(&outside, root.join("a.dict"))?;
        fs::write(root.join("a.idx"), b"term\0\0\0\0\0\0\0\0\x04")?;
        assert_eq!(run(&root, "a.ifo"), Err(DAMAGED));
        fs::write(root.join("local.tsv"), "local\tdata\n")?;
        symlink(&outside, root.join("dictionary.json"))?;
        assert_eq!(run(&root, "local.tsv"), Err(DAMAGED));
        assert!(!root.join("dictionary.kld").exists());
        assert_eq!(fs::read_to_string(&outside)?, "outside\tdata\n");
        Ok(())
    }
}
