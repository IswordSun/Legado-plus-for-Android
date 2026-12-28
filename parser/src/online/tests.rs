// SPDX-License-Identifier: AGPL-3.0-only
use super::*;

fn read(stage: &str, source: Value, body: &str) -> Result<Value> {
    parse(stage, &source.to_string(), "https://example.test", body)
}

#[test]
fn css_and_legacy_rules_share_relative_links_and_page_scope() {
    let html = r#"<section><div class="row"><a href="book/1">海风</a><span>作者：青禾</span></div>
        <div class="row"><a>无效</a></div></section><a class="next" href="?p=2">更多</a>"#;
    let css = json!({"ruleSearch":{
        "bookList":"@css:section .row", "name":"@css:a@text", "bookUrl":"@css:a@href",
        "author":"@css:span@text##^作者：##", "nextPageUrl":"@css:.next@href"}});
    let result = read("search", css, html).unwrap();
    assert_eq!(
        result["items"],
        json!([{"name":"海风","author":"青禾","bookUrl":"book/1"}])
    );
    assert_eq!(result["nextUrl"], "?p=2");
    let legacy = json!({"ruleSearchList":"class.row", "ruleSearchName":"tag.a@text",
        "ruleSearchNoteUrl":"tag.a@href", "ruleSearchAuthor":"tag.span@text##^作者：##"});
    assert_eq!(
        read("search", legacy, html).unwrap()["items"],
        result["items"]
    );
}

#[test]
fn info_scopes_to_the_selected_book() {
    let fields = json!({"init":"@css:.current","name":"@css:h1@text","tocUrl":"@css:a@href",
        "intro":"@css:div@html","coverUrl":"@css:img@src"});
    let info = read(
        "info",
        json!({"ruleBookInfo":fields.to_string()}),
        r#"<h1>别的书</h1><section class="current"><h1>来信</h1><a href="../toc"></a>
        <img src="//example.test/a.jpg"><div><p>春</p><p>秋</p></div></section>"#,
    )
    .unwrap();
    assert_eq!(
        info,
        json!({"name":"来信","tocUrl":"../toc","coverUrl":"//example.test/a.jpg","intro":"春\n秋"})
    );
}

#[test]
fn jsonpath_and_field_templates_resolve_in_each_row() {
    let source = json!({"ruleSearch":{
        "bookList":"@json:$.books[*]", "name":"$.title||$.alt", "author":"writer.name",
        "bookUrl":"{{baseUrl}}/book/{{$.id}}", "kind":"$.tags[*]"}});
    let body = json!({"books":[{"id":11,"alt":"海岛","writer":{"name":"青禾"},"tags":["海","风"]},
        {"id":12,"title":"灯塔"}]});
    let items = read("search", source, &body.to_string()).unwrap();
    assert_eq!(
        items["items"],
        json!([
        {"name":"海岛","author":"青禾","bookUrl":"https://example.test/book/11","kind":"海\n风"},
        {"name":"灯塔","bookUrl":"https://example.test/book/12"}])
    );
    let info = read(
        "info",
        json!({"ruleBookInfo":{"init":"$.books[1]","name":"$.title",
        "tocUrl":"/catalog/{$.id}"}}),
        &body.to_string(),
    )
    .unwrap();
    assert_eq!(info, json!({"name":"灯塔","tocUrl":"/catalog/12"}));
}

#[test]
fn volume_headers_and_toc_order_survive_paging() {
    let source = json!({"ruleToc":{"chapterList":"-$.rows[*]", "chapterName":"n","chapterUrl":"u",
        "isVolume":"header","isVip":"vip","nextTocUrl":"$.next"}});
    let body = json!({"rows":[{"n":"卷一","header":true},{"n":"海","u":"a","header":0,"vip":"false"},
        {"n":"风","u":"b","vip":1},{"n":"空链接"}],"next":"next"});
    let result = read("toc", source, &body.to_string()).unwrap();
    assert_eq!(result["reverse"], true);
    assert_eq!(result["nextUrl"], "next");
    assert_eq!(result["items"].as_array().unwrap().len(), 3);
    assert_eq!(result["items"][0]["isVolume"], true);
    assert_eq!(result["items"][1]["isVip"], false);
    assert_eq!(result["items"][2]["isVip"], true);
}

#[test]
fn chapters_keep_paragraphs_exclude_scripts_and_extract_next_page() {
    let body = r#"<article><p>春<br>夏</p><p>秋</p><script>隐藏</script></article>
        <a href="?p=2">下一页</a>"#;
    let fields = json!({"content":"@css:article@html","nextContentUrl":"@css:a@href"});
    let chapter = read("content", json!({"ruleContent":fields}), body).unwrap();
    assert_eq!(chapter, json!({"text":"春\n夏\n秋","nextUrl":"?p=2"}));
    let fields = json!({"content":"$.body","replaceRegex":"##广告##","nextContentUrl":"$.next"});
    let body = json!({"body":["春","夏广告","秋"],"next":"?p=2"});
    assert_eq!(
        read("content", json!({"ruleContent":fields}), &body.to_string()).unwrap(),
        chapter
    );
}

#[test]
fn xpath_and_regular_expression_lists() {
    let source =
        json!({"ruleSearch":{"bookList":"@xpath://li","name":"./a/text()","bookUrl":"./a/@href"}});
    let doc = r#"<ul><li><a href="b">灯塔</a></li></ul>"#;
    let items = read("search", source, doc).unwrap()["items"].clone();
    assert_eq!(items, json!([{"name":"灯塔","bookUrl":"b"}]));
    let source = json!({"ruleSearch":{"bookList":":([a-z]+)=([^;]+)","name":"$2","bookUrl":"$1"}});
    assert_eq!(read("search", source, "b=灯塔;").unwrap()["items"], items);
}

#[test]
fn no_script_or_invalid_response_is_treated_as_a_successful_chapter() {
    for rule in [
        "@js:secret",
        "$.text<js>secret</js>",
        "{{secret()}}",
        "$.body##广告##@js:secret",
    ] {
        assert!(read("content", json!({"ruleContent":{"content":rule}}), "{}").is_err());
    }
    let source = json!({"ruleContent":{"content":"$.body"}});
    assert!(read("content", source.clone(), r#"{"body":""}"#).is_err());
    assert_eq!(
        read("content", source, "<html>private</html>"),
        Err("书源未返回有效 JSON")
    );
    assert_eq!(read("search", json!({}), "private"), Err(INVALID));
}

#[test]
fn relative_and_lazy_covers_remain_scoped_to_each_result() {
    let html = r#"<section class="book"><a href="/a">海风</a><img src="a.png"></section>
        <section class="book"><a href="/b">灯塔</a><img data-src="../b.jpg?x=1&amp;y=2" src="placeholder"></section>
        <section class="book"><a href="/c">桅杆</a></section>"#;
    let css = json!({"ruleSearch":{"bookList":"@css:.book","name":"@css:a@text","bookUrl":"@css:a@href",
            "coverUrl":"@css:img@data-src||img@src"}});
    let legacy = json!({"ruleSearchList":"class.book","ruleSearchName":"tag.a@text","ruleSearchNoteUrl":"tag.a@href",
            "ruleSearchCoverUrl":"tag.img@data-src||tag.img@src"});
    for source in [css, legacy] {
        let result = read("search", source, html).unwrap();
        assert_eq!(result["items"][0]["coverUrl"], "a.png");
        assert_eq!(result["items"][1]["coverUrl"], "../b.jpg?x=1&y=2");
        assert!(result["items"][2].get("coverUrl").is_none());
    }
    for key in ["ruleCoverUrl", "ruleBookCoverUrl"] {
        let source = json!({key:"tag.img@data-src"});
        assert_eq!(
            read("info", source, html).unwrap()["coverUrl"],
            "../b.jpg?x=1&y=2"
        );
    }
}

#[test]
fn json_cover_fields_follow_their_search_and_detail_scopes() {
    let source = json!({"ruleSearch":{"bookList":"$.results","name":"name","bookUrl":"link","coverUrl":"$.art.url"},
            "ruleBookInfo":{"init":"$.book","coverUrl":"$.cover||$.image.large"}});
    let hits = r#"{"results":[{"name":"雾","link":"/a","art":{"url":"../a.webp"}},{"name":"雨","link":"/b"}]}"#;
    let result = read("search", source.clone(), hits).unwrap();
    assert_eq!(result["items"][0]["coverUrl"], "../a.webp");
    assert!(result["items"][1].get("coverUrl").is_none());
    let detail = r#"{"book":{"image":{"large":"//img.example.test/a.png"}}}"#;
    assert_eq!(
        read("info", source, detail).unwrap()["coverUrl"],
        "//img.example.test/a.png"
    );
}

fn article(body: &str, cleanup: &str) -> Value {
    read(
        "content",
        json!({"ruleContent":{"content":"@css:article@html","replaceRegex":cleanup,
        "nextContentUrl":"@css:.next@href"}}),
        body,
    )
    .unwrap()
}

#[test]
fn selected_art_and_note_offsets_match_kindle_replay() {
    let page = r##"<img src="outside.png"><article><p>测试广告雨停了。</p>
        <img src="panel.png"><p>远处是港口<a role="doc-noteref" href="#note">1</a>。</p>
        <img width="1" height="1" src="beacon.png"><script>not an image</script></article>
        <aside id="note" role="doc-footnote">避风的港湾。</aside><a class="next" href="part/tail">下一页</a>"##;
    let first = article(page, "##测试广告");
    let prefix = "雨停了。\n远处是港口";
    assert_eq!(
        first["images"],
        json!([{"offset":"雨停了。".len(),"url":"panel.png"}])
    );
    assert_eq!(first["nextUrl"], "part/tail");
    assert_eq!(
        first["references"],
        json!([{"start":prefix.len(),"end":prefix.len()+1,"text":"[1] 避风的港湾。"}])
    );
    let other = r#"<article><p>海面亮起一盏灯。</p><img data-src="light.bmp" src="empty.png">
        <p>小船靠岸。</p><img src="../panel.png"><p>船上的人回家了。</p></article>"#;
    let second = article(other, "");
    assert_eq!(
        second["images"],
        json!([{"offset":"海面亮起一盏灯。".len(),"url":"light.bmp"},
            {"offset":"海面亮起一盏灯。\n小船靠岸。".len(),"url":"../panel.png"}])
    );
    let joined = format!(
        "{}\n{}",
        first["text"].as_str().unwrap(),
        second["text"].as_str().unwrap()
    );
    assert_eq!(
        joined,
        "雨停了。\n远处是港口1。\n海面亮起一盏灯。\n小船靠岸。\n船上的人回家了。"
    );
    let plain = article(&page.replace("<img src=\"panel.png\">", ""), "##测试广告");
    assert_eq!(plain["text"], first["text"]);
    assert_eq!(plain["references"], first["references"]);
}

#[test]
fn inline_adjacent_and_literal_image_labels_preserve_prose() {
    let original = "<article><p>岸边有船。</p><p>rain  stops</p><p>〔插图〕</p></article>";
    let html = "<article>!<p>岸!边有船。</p><p>rain !! stops</p><p>〔插图〕</p>!</article>";
    let result = article(&html.replace('!', r#"<img src="repeat.png">"#), "");
    let plain = article(original, "");
    assert_eq!(plain["text"], "岸边有船。\nrain  stops\n〔插图〕");
    assert_eq!(result["text"], plain["text"]);
    let offsets: Vec<_> = result["images"]
        .as_array()
        .unwrap()
        .iter()
        .map(|i| i["offset"].as_u64().unwrap() as usize)
        .collect();
    let rain = "岸边有船。\nrain".len();
    assert_eq!(
        offsets,
        [
            0,
            "岸".len(),
            rain,
            rain,
            plain["text"].as_str().unwrap().len()
        ]
    );
    assert!(plain.get("images").is_none());
}

#[test]
fn image_only_html_in_json_and_bounded_images() {
    let value = json!({"html":r#"<img src="file:///secret"><img src="https://other.invalid/track">
            <img src="hidden.png" hidden><img aria-hidden="true" src="a">
            <img width="1px" src="small.jpg"><img data-original="../a.jpg" src="empty">
            <img src="data:image/png;base64,AAAA">"#});
    let page = read(
        "content",
        json!({"ruleContent":{"content":"$.html"}}),
        &value.to_string(),
    )
    .unwrap();
    assert_eq!(page["text"], "");
    assert_eq!(
        page["images"],
        json!([{"offset":0,"url":"../a.jpg"},{"offset":0,"url":"data:image/png;base64,AAAA"}])
    );
    let page = article(
        &format!("<article>序{}尾</article>", r#"<img src="x">"#.repeat(12)),
        "",
    );
    assert_eq!(page["images"].as_array().unwrap().len(), 8);
    assert_eq!(page["text"], "序尾");
}

#[test]
fn captured_annotations_survive_replacements_without_fabricating_others() {
    let html = r##"<article><p>广告🌱<a id="ref" role="doc-noteref" href="#n1">1</a>_</p>
            <img src="a.jpg"><p>后文</p></article>
            <aside role="doc-footnote" id="n1">两岸之间的狭窄水道。<a href="#ref">返回</a></aside>"##;
    let result = article(html, "##广告(🌱1)##引$1##_##");
    assert_eq!(result["text"], "引🌱1\n后文");
    assert_eq!(result["images"][0]["offset"], "引🌱1".len());
    assert_eq!(
        result["references"][0],
        json!({"start":"引🌱".len(),"end":"引🌱1".len(),"text":"[1] 两岸之间的狭窄水道。"})
    );
    let removed = article(html, "##1##2##〔插图〕##");
    assert!(removed.get("images").is_none());
    assert!(removed.get("references").is_none());
}

#[test]
fn text_only_rules_recover_unique_footnotes_but_not_navigation() {
    let source = json!({"ruleContent":{"content":"@css:article@text","replaceRegex":"##^甲段##引子##继续阅读。##接着读。"}});
    let page = r##"<article><p>甲段真实可见的文字<sup class="reference" id="r1">
            <a href="#cite_note-1">[1]</a></sup>继续阅读。</p>
            <p>正文中的普通数字 <a href="#section">3</a> 保持原样。</p><p id="section">小节</p>
            <ol><li id="cite_note-1"><span class="mw-cite-backlink"><a href="#r1">↑</a></span>
            <span class="reference-text">第一条注释说明。</span></li></ol></article>"##;
    let first = read("content", source.clone(), page).unwrap();
    let refs = first["references"].as_array().unwrap();
    assert_eq!(refs.len(), 1);
    assert_eq!(refs[0]["text"], "[1] 第一条注释说明。");
    let start = refs[0]["start"].as_u64().unwrap() as usize;
    assert_eq!(&first["text"].as_str().unwrap()[start..start + 3], "[1]");
    let other = r##"<article><p>乙段沿用相同编号<a role="doc-noteref" href="#note-body">1</a>继续阅读。</p></article>
        <aside id="note-body" role="doc-footnote">第二条注释说明。</aside>"##;
    let second = read("content", source.clone(), other).unwrap();
    assert_eq!(second["references"][0]["start"], "乙段沿用相同编号".len());
    assert_eq!(second["references"][0]["text"], "[1] 第二条注释说明。");
    let ambiguous = other.replace("</article>", "<p>乙段沿用相同编号1继续阅读。</p></article>");
    assert!(read("content", source, &ambiguous)
        .unwrap()
        .get("references")
        .is_none());
}
