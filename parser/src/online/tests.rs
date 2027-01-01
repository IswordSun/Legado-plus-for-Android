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

#[test]
fn source_review_labels_use_kindle_selectors() {
    let chapter = json!({"chapterReviewUrl":"/comments","contentRule":"$.text"});
    let both = json!({"chapterReviewUrl":"/comments","contentRule":"$.text",
        "reviewSummaryUrl":"summary","summaryListRule":"$.counts","summaryMap":true,
        "paragraphReviewUrl":"reply/{{paraIndex}}","detailListRule":"$.rows[*]","detailContentRule":"$.content"});
    let invalid = json!({"chapterReviewUrl":"<js>fetch()</js>","contentRule":"$.text"});
    let raw = json!([
        ["https://m.jjwxc.net", null],
        ["https://m.jjwxc.net.example.org", null],
        ["https://novel.example",chapter.to_string()],
        ["https://novel.example",both],
        ["https://novel.example",invalid],
        ["https://novel.example",{"enabled":false,"contentRule":"$.text","chapterReviewUrl":"/c"}],
    ]);
    assert_eq!(parse("reviewFlags", &raw.to_string(), "", "").unwrap()["flags"],
        json!([["paragraphReview","chapterReview"],[],["chapterReview"],["paragraphReview","chapterReview"],[],[]]));
}

#[test]
fn review_link_stays_on_site_and_is_followed_once() {
    let spec = json!(["https://book.test", {
        "chapterReviewUrl":"/c/{{chapterId}}","reviewLinkRule":"@css:a@href",
        "reviewList":"@css:article","contentRule":"@css:p@text"
    }]).to_string();
    let mut q = json!({"url":"https://book.test/c/23","chapter":"https://book.test/story?chapterId=23",
        "book":"https://book.test/a","page":1,"paragraph":0});
    assert_eq!(parse("reviewPlan", &spec, &q.to_string(), "").unwrap()["url"], q["url"]);
    let link = "<a href='/new'>查看</a><article><p>甲<br>乙</p></article>";
    let page = |q: &Value, text| parse("reviewPage", &spec, &q.to_string(), text);
    assert!(page(&q, "<a href='//other.test/'>").is_err());
    assert_eq!(page(&q, link).unwrap()["url"], "https://book.test/new");
    q["followed"] = true.into();
    assert_eq!(page(&q, link).unwrap()["items"][0]["body"], "甲\n乙");
}

#[test]
fn review_marks_verify_the_text_and_keep_nonempty_line_numbers() {
    let spec = json!(["https://book.test", {
        "reviewSummaryUrl":"/counts","summaryListRule":"$.counts","summaryMap":true,
        "summaryParagraphsRule":"$.texts","paragraphReviewUrl":"reply/{{paraIndex}}",
        "detailListRule":"$.rows[*]","detailContentRule":"$.content"
    }]).to_string();
    let q = json!({"chapter":"https://book.test/1","book":"https://book.test/a","page":1,
        "paragraph":0,"summary":true,"body":"海风\n \n灯塔"}).to_string();
    let page = |body| parse("reviewPage", &spec, &q, body);
    assert!(page(r#"{"texts":["海风","汽笛"],"counts":{"1":2}}"#).is_err());
    let result = page(r#"{"texts":["海风","灯 塔"],"counts":{"2":3,"0":4,"3":5}}"#).unwrap();
    assert_eq!(result["marks"], json!([{"paragraph":2,"data":"2","count":3,"text":"灯塔","end":7}]));
}

#[test]
fn review_anchors_count_utf16_without_matching_repeated_excerpts() {
    let spec = json!(["https://book.test", {
        "reviewSummaryUrl":"/counts","summaryListRule":"$.counts","summaryMap":true,
        "paragraphReviewUrl":"reply/{{paraIndex}}","detailListRule":"$.rows[*]",
        "detailContentRule":"$.content"
    }]).to_string();
    let q = json!({"chapter":"https://book.test/1","book":"https://book.test/a","page":1,
        "paragraph":0,"summary":true,"body":"　🌊灯 \r\n \n　🌊灯\t\n远处𠮷"}).to_string();
    let result = parse("reviewPage",&spec,&q,r#"{"counts":{"1":3,"2":4,"3":1}}"#).unwrap();
    let marks = &result["marks"];
    assert_eq!(marks[0]["end"],4);
    assert_eq!(marks[1]["end"],13);
    assert_eq!(marks[2]["end"],19);
}

#[test]
fn review_public_reader_excludes_device_authorization() {
    let spec = json!(["https://book.test", {"chapterReviewUrl":"/talk", "contentRule":"$.content",
        "deviceOrigin":"https://auth.test"}]).to_string();
    assert_eq!(parse("reviewPlan", &spec, "", "").unwrap()["flags"], 0);
    let batch = format!("[{spec}]");
    assert_eq!(parse("reviewFlags", &batch, "", "").unwrap()["flags"], json!([[]]));
}

#[test]
fn jinjiang_embedded_replies_are_scoped_and_do_not_execute_script() {
    let spec = r#"["https://m.jjwxc.net",null]"#;
    let q = json!({"book":"https://m.jjwxc.net/book2/72","chapter":"https://m.jjwxc.net/book2/72/3",
        "page":1,"paragraph":0});
    let row = json!({"novelid":"72","chapterid":3,"commentid":"5","replyid":1,"commentauthor":"小舟",
        "commentbody":"甲, ]);<br><img src='https://bad.invalid/a' title='星星'>","ip":"private"});
    let mut rows = vec![row.clone(), row.clone()];
    for key in ["novelid","chapterid","commentid"] {
        let mut wrong = row.clone();
        wrong[key] = 99.into();
        wrong["replyid"] = 2.into();
        rows.push(wrong);
    }
    let page = |args:&str| {
        let html = format!("<div id='comments_72'><div data-commentid='5'><div class='readbody'>\
            <img alt='[月亮]'></div><div class='replycontent'><script>{args}</script></div></div></div>");
        parse("reviewPage",spec,&q.to_string(),&html).unwrap()["items"][0].clone()
    };
    let script = format!("document.write(showReplyList({}, 'reply_5', '32', '0', 1));",json!(rows));
    let item=page(&script);
    assert_eq!(item["body"],"[月亮]");
    assert_eq!(item["inlineReplies"].as_array().unwrap().len(),1);
    assert_eq!(item["replies"],32);
    assert_eq!(item["replyTo"]["thread"]["initial"],5);
    assert_eq!(item["inlineReplies"][0]["body"],"甲, ]);\n[星星]");
    assert!(!item.to_string().contains("private"));
    assert!(!item.to_string().contains("invalid"));
    assert_eq!(page(&script.replace("reply_5","reply_6"))["replies"],0);
    assert_eq!(page("document.write(showReplyList(eval(foo())))")["replies"],0);
}

#[test]
fn jinjiang_chapter_thread_continues_after_inline_rows_and_stops_at_total() {
    let spec = r#"["https://m.jjwxc.net",null]"#;
    let mut q = json!({"book":"https://m.jjwxc.net/book2/72","chapter":"https://m.jjwxc.net/book2/72/3",
        "page":4,"paragraph":0});
    let row = |n| json!({"novelid":72,"chapterid":"3","commentid":"5","replyid":n,
        "commentauthor":"小舟","commentbody":format!("楼层 {n}")});
    let html = format!("<span id='comment_default_reply_limit' data-limit='2'></span>\
        <div id='comments_72'><div data-commentid='5'><div class='readbody'>主评</div>\
        <div class='replycontent'><script>document.write(showReplyList({},'reply_5','5','0',1));\
        </script></div></div></div>",json!([row(1),row(2)]));
    let first = parse("reviewPage",spec,&q.to_string(),&html).unwrap();
    assert_eq!(first["items"][0]["more"],true);
    q["reply"]=first["items"][0]["replyTo"].clone();
    let plan=|q:&Value| parse("reviewPlan",spec,&q.to_string(),"");
    let page=|q:&Value,rows:Value| parse("reviewPage",spec,&q.to_string(),
        &json!({"code":200,"data":{"reply_list":rows}}).to_string());
    q["page"]=2.into();
    let next=plan(&q).unwrap();
    assert_eq!(next["url"],"https://www.jjwxc.net/app.jjwxc/Pc/Comment/getCommentAndReplyList?novelid=72&chapterid=3&commentid=5&offset=2&limit=2");
    assert_eq!(next["referer"],"https://www.jjwxc.net/comment.php?novelid=72&chapterid=3&page=4");
    let second=page(&q,json!([row(3),row(4)])).unwrap();
    assert_eq!(second["items"][1]["body"],"楼层 4");
    assert_eq!(second["more"],true);
    let mut unrelated=row(4);
    unrelated["commentid"]=15.into();
    assert!(page(&q,json!([unrelated])).is_err());
    assert!(page(&q,json!([row(3),row(4),row(5)])).is_err());
    assert!(page(&q,Value::Null).is_err());
    q["page"]=3.into();
    assert!(plan(&q).unwrap()["url"].as_str().unwrap().ends_with("offset=4&limit=2"));
    assert_eq!(page(&q,json!([row(5)])).unwrap()["more"],false);
    assert_eq!(page(&q,json!([])).unwrap()["more"],false);
    for n in [1,4,100000] {
        q["page"]=n.into();
        assert!(plan(&q).is_err());
    }
    q["page"]=2.into();
    q["chapter"]="https://m.jjwxc.net/book2/72/4".into();
    assert!(plan(&q).is_err());
    q["chapter"]="https://m.jjwxc.net/book2/72/3".into();
    q["paragraph"]=2.into();
    assert!(plan(&q).is_err());
    q["paragraph"]=0.into();
    q["reply"]["thread"]["limit"]=500.into();
    assert!(plan(&q).is_err());
}

#[test]
fn jinjiang_reviews_use_only_exact_hosts_and_matching_novel_ids() {
    let spec = r#"["https://m.jjwxc.net",null]"#;
    let mut q = json!({"book":"https://m.jjwxc.net/book2/72", "page":2, "paragraph":0,
        "chapter":"https://www.jjwxc.net/onebook.php?chapterid=3&novelid=72"});
    let plan = |q: &Value| parse("reviewPlan", spec, &q.to_string(), "");
    let url = "https://www.jjwxc.net/comment.php?novelid=72&chapterid=3&page=2";
    assert_eq!(plan(&q).unwrap()["url"], url);
    q["chapter"] = "https://m.jjwxc.net/book2/72/3".into();
    assert_eq!(plan(&q).unwrap()["url"], url);
    for bad in ["https://m.jjwxc.net/book2/71/3", "https://m.jjwxc.net/book2/72/0",
        "https://m.jjwxc.net/book2/72", "https://m.jjwxc.net.example.com/book2/72/3",
        "https://www.jjwxc.net/onebook.php?novelid=72&chapterid=1&chapterid=3",
        "https://user@m.jjwxc.net/book2/72/3", "https://m.jjwxc.net:8000/book2/72/3"] {
        q["chapter"]=bad.into();
        assert!(plan(&q).is_err(), "{bad}");
    }
}

#[test]
fn jinjiang_review_alignment_rejects_partial_or_mismatched_chapters() {
    let spec = r#"["https://www.jjwxc.net",null]"#;
    let mut q = json!({"book":"https://m.jjwxc.net/book2/72","chapter":"https://m.jjwxc.net/book2/72/3",
        "page":1,"paragraph":0,"summary":true,"body":"海风\n\n一盏灯"});
    let page = |q:&Value, text:&str| parse("reviewPage",spec,&q.to_string(),text);
    assert!(page(&q, r#"{"code":403,"data":[]}"#).is_err());
    let empty = page(&q, r#"{"code":200,"data":[]}"#).unwrap();
    assert_eq!(empty, json!({"marks":[]}));
    let next = page(&q, r#"{"code":200,"data":[{"paragraph_id":2,"comment_total":"5"}]}"#).unwrap();
    q["counts"]=next["counts"].clone();
    q["followed"]=true.into();
    let doc = |s:&str| format!("<div id='paragraph_comment_content'>{s}</div>");
    let ok = page(&q,&doc("海 风<br><br>一<b>盏</b>灯")).unwrap();
    assert_eq!(ok["marks"], json!([{"paragraph":2,"data":"2","count":5,"text":"一盏灯","end":7}]));
    for text in ["海风", "海风<br>另一段", "海风<br>一盏灯<br>多一段"] {
        assert!(page(&q,&doc(text)).is_err());
    }
}

#[test]
fn jinjiang_reviews_ignore_other_paragraphs_and_scope_reply_pages() {
    let spec = r#"["https://m.jjwxc.net",null]"#;
    let mut q = json!({"book":"https://m.jjwxc.net/book2/72","chapter":"https://m.jjwxc.net/book2/72/3",
        "page":1,"paragraph":2});
    let response = json!({"code":200,"data":{"commentList":[
        {"paragraph_id":1,"commentBody":"错段"},
        {"paragraph_id":2,"commentId":"31","replyTotal":"12","commentBody":"甲&lt;br&gt;乙"}
    ],"commentTotal":2}});
    let result = parse("reviewPage",spec,&q.to_string(),&response.to_string()).unwrap();
    assert_eq!(result["items"].as_array().unwrap().len(),1);
    assert_eq!(result["items"][0]["body"],"甲\n乙");
    q["reply"]=result["items"][0]["replyTo"].clone();
    q["page"]=2.into();
    let plan = parse("reviewPlan",spec,&q.to_string(),"").unwrap();
    assert!(plan["url"].as_str().unwrap().contains("&commentid=31&offset=10&limit=10"));
    q["paragraph"]=3.into();
    assert!(parse("reviewPlan",spec,&q.to_string(),"").is_err());
}

#[test]
fn paragraph_map_supports_nested_counts_and_opaque_ids() {
    let spec = json!(["https://book.test", {
        "reviewSummaryUrl":"/counts/{{bookId}}/{{chapterId}}", "indexBase":0,
        "summaryListRule":"$.data.data","summaryMap":true,
        "summaryParagraphDataRule":"$.key","reviewDetailUrl":"/reply/{{paraData}}",
        "detailListRule":"$.data.data_list[*]","detailContentRule":"$.comment.common.content.text"
    }]).to_string();
    let q = json!({"chapter":"https://book.test/read?item_id=17&id=1",
        "book":"https://book.test/list?book_id=29","page":1,
        "paragraph":0,"summary":true,"body":"甲\n乙\n丙"}).to_string();
    assert_eq!(parse("reviewPlan", &spec, &q, "").unwrap()["url"], "https://book.test/counts/29/17");
    let body = r#"{"data":{"data":{"0":{"key":"a/b","count":"2"},"1":{"count":3},"2":{"count":-1}}}}"#;
    let result = parse("reviewPage", &spec, &q, body).unwrap();
    assert_eq!(result["marks"].as_array().unwrap().len(), 2);
    assert_eq!(result["marks"][0]["data"], "a/b");
    assert_eq!(result["marks"][0]["count"], 2);
    assert_eq!(result["marks"][1]["data"], "1");
    assert_eq!(result["marks"][1]["count"], 3);
}

#[test]
fn public_review_programs_are_local_bounded_and_keep_opaque_paragraph_keys() {
    let mut spec=json!(["https://books.test",{
        "reviewSummaryUrl":"<js>'/count'</js>", "summaryListRule":"$.items[*]",
        "summaryParagraphIndexRule":"@js:src.index+1","summaryCountRule":"$.count",
        "summaryParagraphDataRule":"@js:src.id+'|'+book.bookUrl.slice(-2)",
        "reviewDetailUrl":"@js:'/comment/'+encodeURIComponent(paraData)",
        "detailListRule":"$.rows[*]", "detailContentRule":"@js:format(src.get('words'))"
    },"function format(words){return JSON.stringify({text:words.get(0)+words.size()})}"]);
    let mut q = json!({"chapter":"https://books.test/c1","book":"https://books.test/29",
        "page":1,"paragraph":0,"summary":true,"body":"甲\n乙"});
    let plan = |s:&Value,q:&Value| parse("reviewPlan",&s.to_string(),&q.to_string(),"");
    let read = |s:&Value,q:&Value,raw:&str| parse("reviewPage",&s.to_string(),&q.to_string(),raw);
    assert_eq!(plan(&spec,&q).unwrap()["url"],"https://books.test/count");
    let rows = r#"{"items":[{"index":1,"count":3,"id":"a/b"}]}"#;
    let marks=read(&spec,&q,rows).unwrap();
    assert_eq!(marks["marks"][0]["data"],"a/b|29");
    assert_eq!(marks["marks"][0]["paragraph"],2);
    q["paragraphData"]=marks["marks"][0]["data"].clone();
    q["summary"]=json!(false);
    q["paragraph"]=json!(2);
    assert_eq!(plan(&spec,&q).unwrap()["url"],"https://books.test/comment/a%2Fb%7C29");
    let comments=r#"{"rows":[{"words":["灯","塔"]}]}"#;
    assert_eq!(read(&spec,&q,comments).unwrap()["items"][0]["body"],"灯2");
    // A library may declare an unused optional Java alias. It should not
    // alter an unrelated public comment, or provide a usable host object.
    spec[2]=json!(format!("var Optional=Packages.java.util.Arrays; {}",spec[2].as_str().unwrap()));
    assert_eq!(read(&spec,&q,comments).unwrap()["items"][0]["body"],"灯2");
    let mut unavailable=spec.clone();
    unavailable[1]["detailContentRule"]=json!("@js:Optional.toString()");
    assert!(read(&unavailable,&q,comments).is_err());
    spec[1]["reviewDetailUrl"]=json!("@js:'https://other.test/'+paraData");
    assert!(plan(&spec,&q).is_err());
    spec[1]["reviewDetailUrl"]=json!("/comments/{{paraData}}");
    for expr in ["@js:java.ajax('x')","@js:while(true){}"] {
        spec[1]["detailContentRule"]=json!(expr);
        assert!(read(&spec,&q,comments).is_err());
    }
}

#[test]
fn public_review_post_keeps_json_and_rejects_non_public_options() {
    let mut spec=json!(["https://books.test",{
        "reviewSummaryUrl":"/summary","summaryListRule":"$.data","summaryMap":true,
        "reviewDetailUrl":"@js:'/list,'+JSON.stringify({method:'POST',body:{id:paraData,page:page}})",
        "detailListRule":"$.data.rows[*]","detailContentRule":"$.text"
    }]);
    let q=json!({"chapter":"https://books.test/c","book":"https://books.test/b",
        "paragraph":1,"page":2,"paragraphData":"a{{key}}|乙"}).to_string();
    let plan=|spec:&Value|parse("reviewPlan",&spec.to_string(),&q,"");
    let ok=plan(&spec).unwrap();
    assert_eq!(ok["url"],"https://books.test/list");
    assert_eq!(serde_json::from_str::<Value>(ok["queryJson"].as_str().unwrap()).unwrap(),
        json!({"id":"a{{key}}|乙","page":2}));
    let response = format!("\u{feff}{}",json!({"code":0,"data":json!({"rows":[{"text":"清风"}]}).to_string()}));
    assert_eq!(parse("reviewPage",&spec.to_string(),&q,&response).unwrap()["items"][0]["body"],"清风");
    assert!(parse("reviewPage",&spec.to_string(),&q,r#"{"code":429,"data":{"rows":[]}}"#).is_err());
    for bad in ["{method:'POST',body:{},headers:{Cookie:'x'}}","{method:'POST',body:'invalid'}",
        "{method:'DELETE'}","{method:'POST',body:{},js:'x'}"] {
        spec[1]["reviewDetailUrl"]=json!(format!("@js:'/list/'+paraIndex+','+JSON.stringify({bad})"));
        assert!(plan(&spec).is_err());
    }
}

#[test]
fn public_review_service_errors_are_not_empty_lists() {
    for bad in [
        json!({"code":"LOGIN_REQUIRED", "data":[]}),
        json!({"code":0,"data":"{\"code\":403,\"data\":[]}"}),
        json!({"data":{"success":false}}),
        json!({"data":"[broken"}),
    ] {
        assert!(review_rules::response(bad.to_string().as_bytes()).is_err());
    }
    let wrapped = json!({"code":"0","data":"\u{feff}[{\"count\":3}]"});
    assert_eq!(review_rules::response(wrapped.to_string().as_bytes()).unwrap()["data"][0]["count"], 3);
}

#[test]
fn search_accepts_detail_responses_only_on_full_book_url_matches() {
    let source = json!({
        "bookUrlPattern": r"https://books\.example/work/[0-9]+",
        "ruleSearch": {"bookList":"$.hits[*]", "name":"$.title", "bookUrl":"$.url"},
        "ruleBookInfo": {"init":"@css:.work","name":"@css:h1@text", "author":"@css:b@text",
                         "bookUrl":"@css:a@href"}
    });
    let url = "https://books.example/work/9007199254740993";
    let html = "<h1>无关标题</h1><div class='work'><h1>山海</h1><b>江水</b><a href='/wrong'>链接</a></div>";
    let result = parse("search", &source.to_string(), url, html).unwrap();
    assert_eq!(result["items"], json!([{"name":"山海","author":"江水","bookUrl":url}]));
    assert_eq!(result["hasMore"], false);
    let regular = r#"{"hits":[{"title":"山海","url":"/work/4"}]}"#;
    for other in ["https://query.example/search", "https://books.example/work/42?similar=1"] {
        let result = parse("search", &source.to_string(), other, regular).unwrap();
        assert_eq!(result["items"][0]["bookUrl"], "/work/4");
    }
    assert!(parse("search", &source.to_string(), url, "<p>空白</p>").is_err());
    let mut invalid = source.clone();
    invalid["bookUrlPattern"] = json!("[");
    assert_eq!(parse("search", &invalid.to_string(), url, regular).unwrap()["items"][0]["name"],"山海");
    let mut legacy = json!({"ruleBookUrlPattern": source["bookUrlPattern"],"ruleBookName":"@css:h1@text"});
    assert_eq!(parse("search", &legacy.to_string(), url, "<h1>海</h1>").unwrap()["items"][0]["name"],"海");
    // As on Kindle, an explicitly blank modern pattern disables its legacy alias.
    legacy["bookUrlPattern"] = json!("");
    legacy["ruleSearch"] = source["ruleSearch"].clone();
    assert_eq!(parse("search", &legacy.to_string(), url, regular).unwrap()["items"][0]["bookUrl"], "/work/4");
}

#[test]
fn zero_based_review_offsets_do_not_mix_chapters_or_advertise_a_phantom_page() {
    let mut rule = json!(["https://books.test", {
        "reviewSummaryUrl":"https://discussion.test/ch/{{bookId}}/{{chapterId}}/counts",
        "summaryMap":true,"indexBase":0,"summaryListRule":"$.data",
        "reviewDetailUrl":"https://discussion.test/ch/{{bookId}}/{{chapterId}}?p={{paraIndex}}&from={{offset}}",
        "detailListRule":"$.data.comments[*]","detailContentRule":"$.text","pageSize":2,
        "detailHasMoreRule":"$.data.has_more","detailTotalRule":"$.data.total"
    }]);
    let mut q = json!({"book":"https://books.test/book/9007199254740993",
        "chapter":"https://books.test/reader/9007199254740995","page":1,
        "paragraph":0,"summary":true,"body":"第一段\n\n第二段"});
    let call = |s:&Value,query:&Value,stage,raw:&str| parse(stage,&s.to_string(),&query.to_string(),raw);
    let marks = call(&rule,&q,"reviewPage",r#"{"ok":true,"data":{"0":101,"1":3,"10000":1}}"#).unwrap();
    assert_eq!(marks["marks"].as_array().unwrap().len(),2);
    assert_eq!(marks["marks"][0]["count"],101);
    assert_eq!(marks["marks"][1]["data"],"1");
    q["summary"]=json!(false);
    q["paragraph"]=json!(2);
    let plan=|r:&Value,q:&Value|call(r,q,"reviewPlan","");
    assert_eq!(plan(&rule,&q).unwrap()["url"],"https://discussion.test/ch/9007199254740993/9007199254740995?p=1&from=0");
    let mut page = json!({"ok":true,"data":{"comments":[{"text":"甲"}],"has_more":true,"total":"3"}});
    let first = call(&rule,&q,"reviewPage",&page.to_string()).unwrap();
    assert_eq!(first["more"],true);
    assert_eq!(first["total"],3);
    q["page"]=json!(2);
    assert!(plan(&rule,&q).unwrap()["url"].as_str().unwrap().ends_with("?p=1&from=2"));
    page["data"]["comments"]=json!([{"text":"乙"},{"text":"丙"}]);
    page["data"]["has_more"]=json!(false);
    let last = call(&rule,&q,"reviewPage",&page.to_string()).unwrap();
    assert_eq!(last["more"],false);
    assert_eq!(last["items"][1]["body"],"丙");
    page["data"]["has_more"]=json!("invalid");
    assert!(call(&rule,&q,"reviewPage",&page.to_string()).is_err());
    page["data"]["has_more"]=Value::Null;
    assert!(call(&rule,&q,"reviewPage",&page.to_string()).is_err());
    rule[1].as_object_mut().unwrap().remove("detailHasMoreRule");
    assert_eq!(call(&rule,&q,"reviewPage",&page.to_string()).unwrap()["more"],false);
    rule[1]["pageSize"]=json!(9999);
    assert!(plan(&rule,&q).unwrap()["url"].as_str().unwrap().ends_with("&from=100"));
    assert!(call(&rule,&q,"reviewPage",r#"{"ok":false,"data":{"comments":[],"total":0}}"#).is_err());
}

#[test]
fn declared_script_badges_never_enable_unsupported_requests() {
    let script = json!({"enabled":true, "reviewSummaryUrl":"<js>bind(java,source);summary()</js>",
        "summaryListRule":"$.data","summaryParagraphIndexRule":"$.index","summaryCountRule":"$.count",
        "reviewDetailUrl":"{{detail(paraData)}}","detailListRule":"$.rows","detailContentRule":"@js:item(result)",
        "reviewQuoteUrl":"/replies"});
    let mut disabled = script.clone();
    disabled["enabled"] = "False".into();
    let mut partial = script.clone();
    partial["detailContentRule"] = Value::Null;
    let mut private = script.clone();
    private["deviceOrigin"] = "https://auth.test".into();
    let raw = json!([
        ["https://example.test",script.to_string()],
        ["https://example.test",{"chapterReviewUrl":"<js>chapter(java)</js>","contentRule":"$.body"}],
        ["https://example.test",{"reviewQuoteUrl":"/replies","contentRule":"$.body"}],
        ["https://example.test",disabled], ["https://example.test",partial],
        ["https://example.test",private], ["https://m.jjwxc.net",null],
    ]);
    let data = parse("reviewFlags",&raw.to_string(),"","").unwrap();
    assert_eq!(data["pending"],json!([1,2,0,0,0,0,0]));
    assert_eq!(data["flags"],json!([[],[],[],[],[],[],["paragraphReview","chapterReview"]]));
    let rejected = json!(["https://example.test",script]);
    assert_eq!(parse("reviewPlan",&rejected.to_string(),"","").unwrap()["flags"],0);
}
