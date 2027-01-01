// SPDX-License-Identifier: AGPL-3.0-only
use std::{env, fs, path::PathBuf};

fn part<'a>(src: &'a str, from: &str, to: &str) -> &'a str {
    let rest = &src[src.find(from).expect(from)..];
    &rest[..rest.find(to).expect(to)]
}

fn main() {
    for key in ["KINDLE_ROOT", "PLUS_NATIVE"] {
        println!("cargo:rerun-if-env-changed={key}");
    }
    let engine = PathBuf::from(env::var("KINDLE_ROOT").unwrap()).join("engine");
    let native = env::var("PLUS_NATIVE").unwrap();
    for lib in ["projection", "stb"] {
        println!("cargo:rerun-if-changed={native}/lib{lib}.a");
        println!("cargo:rustc-link-arg-bin=plus-reader={native}/lib{lib}.a");
    }
    println!("cargo:rustc-link-search=native={native}");
    let out = PathBuf::from(env::var("OUT_DIR").unwrap());
    // Absolute paths preserve the shared HTML module's relative Jsoup import.
    let mut modules = String::new();
    for name in ["html", "jsonpath", "rule_analyzer", "list", "web_auth", "page_state", "public_reading"] {
        let path = engine
            .join(format!("rules/{name}.rs"))
            .canonicalize()
            .unwrap();
        println!("cargo:rerun-if-changed={}", path.display());
        modules.push_str(&format!(
            "#[allow(dead_code)] #[path = {path:?}] mod {name};\n"
        ));
    }
    println!(
        "cargo:rerun-if-changed={}",
        engine.join("jsoup.rs").display()
    );
    println!(
        "cargo:rerun-if-changed={}",
        engine.join("java_regex.rs").display()
    );
    fs::write(out.join("source_modules.rs"), modules).unwrap();
    let engine = engine.canonicalize().unwrap();
    let mut scripts = String::new();
    for (name, file) in [
        ("login_form", "rules/login_form.rs"),
        ("login_response", "rules/login_response.rs"),
        ("legacy_script", "rules/legacy_script.rs"),
        ("url_script", "rules/url_script.rs"),
        ("script_request", "script_request.rs"),
        ("script_dates", "script_dates.rs"),
        ("android_chinese", "android_chinese.rs"),
        ("script_store", "rules/script_store.rs"),
        ("script_value", "rules/script_value.rs"),
        ("script_selectors", "script_selectors.rs"),
    ] {
        let path = engine.join(file);
        println!("cargo:rerun-if-changed={}", path.display());
        scripts.push_str(&format!("#[path = {path:?}] mod {name};\n"));
    }
    println!("cargo:rerun-if-changed={}", engine.join("script_request.js").display());
    let http = engine.join("script_http.js");
    println!("cargo:rerun-if-changed={}", http.display());
    scripts.push_str(&format!(
        "const RESPONSE_HELPERS: &str = include_str!({http:?});\n"
    ));
    println!("cargo:rerun-if-changed={}",engine.join("rules/script_library.rs").display());
    println!("cargo:rerun-if-changed={}", engine.join("script_namespaces.js").display());
    let prelude = engine.join("rules/script_prelude.js");
    println!("cargo:rerun-if-changed={}", prelude.display());
    println!(
        "cargo:rerun-if-changed={}",
        engine.join("script_selectors.js").display()
    );
    scripts.push_str(&format!(
        "const PRELUDE: &str = include_str!({prelude:?});\n"
    ));
    fs::write(out.join("script_modules.rs"), scripts).unwrap();
    let read = |name: &str| {
        let path = engine.join(name);
        println!("cargo:rerun-if-changed={}", path.display());
        fs::read_to_string(path).unwrap()
    };
    let mut epub = read("epub.rs");
    fs::write(out.join("epub_reference.rs"), read("epub_reference.rs")).unwrap();
    fs::write(out.join("font_face.rs"), read("vector/src/font_face.rs")).unwrap();
    // Keep the same raster limits and names. Android samples ordinary
    // illustrations directly. Fixed pages use the shared page decoder.
    let start = epub
        .find("    let pixels = image.width * image.height;")
        .unwrap();
    let end = start
        + epub[start..]
            .find("    let parent = target.parent()")
            .unwrap();
    epub.replace_range(
        start..end,
        r#"
    let _ = cover;
    if extension == "svg" {
        return crate::layout::illustration(directory, path, budget)
            .ok_or_else(|| "could not render EPUB SVG".into());
    }
    let target = base.with_extension(extension);
    if target.is_file() { return Ok(target); }
    let bytes = member(zip, path, MAX_RASTER)?;
    if image.bytes <= MAX_IMAGE && image.width * image.height <= budget &&
        !covers::decodes_at_limit(&bytes, budget) { return Err("unsupported EPUB image".into()); }
"#,
    );
    // A Kindle-only migration for old grayscale shelf thumbnails calls its
    // device page decoder. Android already reads the original member above.
    if let Some(start) = epub.find("pub(super) fn scaled_cover(") {
        let end = start
            + epub[start..]
                .find("pub(super) fn cover_file(")
                .expect("EPUB cover extraction entry");
        epub.replace_range(start..end, "");
    }
    epub.push_str(
        r#"
impl Publication {
    pub fn rtl(&self) -> bool { self.rtl }
    pub fn origin_path(&self,index:usize) -> Option<&str> {
        self.chapters.get(index).or_else(||self.supplemental(index).map(|s| &s.chapter))
            .map(|c| c.path.as_str())
    }
}
"#,
    );
    fs::write(
        out.join("epub.rs"),
        epub.replace("reader_core::util::hash::md5_hex", "crate::md5_hex"),
    )
    .unwrap();
    fs::write(
        out.join("kindle_epub_sections.rs"),
        read("epub_sections.rs"),
    )
    .unwrap();
    fs::write(out.join("imported-epub.css"), read("imported-epub.css")).unwrap();
    fs::write(out.join("fixed_epub.rs"), read("fixed_epub.rs")).unwrap();
    let fixed = read("fixed_pages.rs");
    // Share the Kindle page count, subprocess limits and PDF outline validation.
    let folio = [
        part(&fixed, "const MAX_PAGES:", "\n"),
        part(
            &fixed,
            "const MAX_OUTLINE_ITEMS:",
            "pub(super) const INDEX:",
        ),
        part(&fixed, "struct OutlineEntry {", "\n}"),
        "}",
        part(&fixed, "fn decoder_command(", "fn decode_to_file("),
        part(&fixed, "fn title(text:", "fn pdf_outline("),
    ]
    .join("\n");
    assert!(folio.contains("\"kindle-pages\""));
    fs::write(
        out.join("folio_shared.rs"),
        folio.replace("\"kindle-pages\"", "\"libpluspages.so\""),
    )
    .unwrap();
    fs::write(
        out.join("epub_links.rs"),
        format!(
            "{}\n{}",
            part(
                &fixed,
                "const EPUB_LINK_HEADER:",
                "const MAX_OUTLINE_ITEMS:"
            ),
            part(&fixed, "fn epub_links(", "pub(super) fn render(")
        ),
    )
    .unwrap();
    let mobi = read("mobi.rs");
    assert!(mobi.contains("with_file_name(\"kindle-mobi\")"));
    fs::write(
        out.join("mobi.rs"),
        mobi.replace("\"kindle-mobi\"", "\"libplusmobi.so\""),
    )
    .unwrap();
    let covers = read("covers.rs");
    fs::write(
        out.join("covers.rs"),
        format!(
            "use std::ffi::{{c_int,c_void}};\nuse std::io::{{self, Write}};\n{}{}\n{}\n{}",
            part(&covers, "const PNG_SIGNATURE:", "unsafe extern \"C\""),
            part(&covers, "unsafe extern \"C\"", "pub fn is_cover_file"),
            part(
                &covers,
                "pub(super) fn image_dimensions",
                "pub(super) fn valid_thumbnail"
            ),
            part(&covers, "fn png_chunk(", "pub(super) fn shared_thumbnail(")
        ),
    )
    .unwrap();
    fs::write(
        out.join("local_books.rs"),
        part(
            &read("local_books.rs"),
            "pub(super) fn chapter_heading",
            "fn load_index",
        ),
    )
    .unwrap();
    // Pull just the local KLD1 builder. The Android snapshot omits the
    // Kindle catalog, lock and inbox commands. KINDLE_ROOT may include them.
    let dict = read("dictionaries.rs");
    let builder = part(&dict, "// KLD1, data-end", "#[cfg(test)]");
    fs::write(
        out.join("dictionary_builder.rs"),
        format!(
            "{}\n{}\n{}",
            part(&dict, "const MAX_ENTRIES:", "\n\n"),
            builder.split("fn candidates(").next().unwrap(),
            &dict[dict.find("#[cfg(test)]").unwrap()..],
        ),
    )
    .unwrap();
    for name in ["document_import", "fb2"] {
        let file = format!("{name}.rs");
        fs::write(out.join(&file), read(&file)).unwrap();
    }
    for kind in ["html", "docx", "rtf"] {
        let file = format!("document_{kind}.rs");
        fs::write(out.join(format!("kindle_{file}")), read(&file)).unwrap();
    }
    let mut modules = String::new();
    for name in [
        "epub",
        "document_import",
        "fb2",
        "fixed_epub",
        "mobi",
        "covers",
        "local_books",
        "font_face",
    ] {
        let path = out.join(format!("{name}.rs"));
        modules.push_str(&format!(
            "#[allow(dead_code)] #[path={path:?}] mod {name};\n"
        ));
    }
    fs::write(out.join("modules.rs"), modules).unwrap();
}
