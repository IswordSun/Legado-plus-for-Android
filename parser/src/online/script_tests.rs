// SPDX-License-Identifier: AGPL-3.0-only
use super::*;

fn page(stage: &str, source: Value, body: &str) -> Result<Value> {
    parse(
        stage,
        &source.to_string(),
        "https://books.test/search",
        body,
    )
}

#[test]
fn json_rows_scripts_and_replacements_have_the_correct_inputs() {
    let data = json!({"items":[
        {"id":1,"book":"海风","name":"作者：青禾"},
        {"id":2,"book":"灯塔","name":"作者：小舟"}
    ]});
    let source = json!({"ruleSearch":{
        "bookList": "$.items[*]@js:result.toArray().reverse()",
        "name":"@js:result.book + JSON.parse(result).id",
        "author":"$.name##^作者：##<js>result + '写'</js>{{result}}##写$##著",
        "bookUrl":"@js:'/book/' + result.id",
        "intro":"@js:java.getString('$.book') + '##' + result.id",
        "kind": "$.book@js:result+'档'"
    }});
    let rows = page("search", source, &data.to_string()).unwrap();
    assert_eq!(
        rows["items"],
        json!([
            {"name":"灯塔2","author":"小舟著","bookUrl":"/book/2","intro":"灯塔##2","kind":"灯塔档"},
            {"name":"海风1","author":"青禾著","bookUrl":"/book/1","intro":"海风##1","kind":"海风档"}
        ])
    );
}

#[test]
fn html_rows_are_elements_and_jsoup_selects_the_right_descendant() {
    let data = r#"<article><a href="/1">灯塔</a><i>甲</i></article>
        <article><a href="/2">海风</a><i>乙</i></article>"#;
    let rule = json!({"ruleSearch":{
        "bookList":"@css:article@js:result.toArray().reverse()",
        "name":"@js:result.select('a').text()",
        "bookUrl":"@js:result.select('a').attr('href')",
        "author":"@js:java.getString('i@text')",
        "intro":"@css:a@text@js:result + (src.includes('href') ? '简介' : '丢失')"
    }});
    let result = page("search", rule, data).unwrap();
    assert_eq!(
        result["items"],
        json!([
            {"name":"海风","author":"乙","bookUrl":"/2","intro":"海风简介"},
            {"name":"灯塔","author":"甲","bookUrl":"/1","intro":"灯塔简介"}
        ])
    );
}

#[test]
fn markup_and_json_can_alternate_with_authored_steps() {
    let source = json!({"ruleToc":{
        "chapterList":"<js>JSON.parse(result).parts</js>$[*]<js>result.slice(1)</js>$[*]",
        "chapterName":"@js:java.toNumChapter(result.title)",
        "chapterUrl":"$.link<js>result.toUpperCase()</js>/text/{{result}}",
        "isVip":"@js:result.vip === 1",
        "nextTocUrl":"$.next@js:result + '?p=2'"
    }});
    let data = json!({"parts":[{},{"title":"第十二章","link":"abc","vip":1}],"next":"next"});
    let result = page("toc", source, &data.to_string()).unwrap();
    assert_eq!(result["nextUrl"], "next?p=2");
    assert_eq!(
        result["items"],
        json!([
            {"name":"第12章","url":"/text/ABC","isVolume":false,"isVip":true,"isPay":false}
        ])
    );
    let info = json!({"ruleBookInfo":{
        "init":"@css:section<js>result.replace('船','舟')</js>",
        "name":"h1@text@js:result.trim()",
        "tocUrl":"@js:java.getString('a@href', true)"
    }});
    let info = page(
        "info",
        info,
        "<h1>忽略</h1><section><h1> 船 </h1><a href='list'>目录</a></section>",
    )
    .unwrap();
    assert_eq!(
        info,
        json!({"name":"舟","tocUrl":"https://books.test/list"})
    );
}

#[test]
fn chapter_script_preserves_document_for_next_link_and_note_resolution() {
    let html = r##"<article><p>序：风🌙<a epub:type="noteref" href="#n">[1]</a>吹。</p></article>
        <aside epub:type="footnote" id="n">灯塔的校注</aside><a class="more" href="two">下一页</a>"##;
    let common = json!({"ruleContent":{
        "content":"@css:article@html",
        "nextContentUrl":"a.more@href"
    }});
    let scripted = json!({"ruleContent":{
        "content":"<js>result.replace('序：','')</js>@css:article@html<js>result</js>",
        "nextContentUrl":"a.more@href@js:result[0].trim()"
    }});
    let expected = page("content", common, &html.replace("序：", "")).unwrap();
    assert!(
        expected["references"]
            .as_array()
            .is_some_and(|v| v.len() == 1),
        "{expected}"
    );
    assert_eq!(expected["nextUrl"], "two");
    assert_eq!(page("content", scripted, html).unwrap(), expected);
}

#[test]
fn no_script_side_effects_from_a_page_or_another_field() {
    let trap = "@js:throw new Error('text only')";
    let data = json!([{"name":trap},{"name":"清晨"}]);
    let source = json!({"ruleSearch":{
        "bookList":"$[*]",
        "name":"$.name<js>globalThis.other=1; result</js>{{result}}",
        "author":"@js:typeof other",
        "bookUrl":"@js:baseUrl + '/book'"
    }});
    let result = page("search", source, &data.to_string()).unwrap();
    assert_eq!(result["items"][0]["name"], trap);
    for row in result["items"].as_array().unwrap() {
        assert_eq!(row["author"], "undefined");
        assert_eq!(row["bookUrl"], "https://books.test/search/book");
    }
    let source = json!({"ruleContent":{"content":
        "@js:[typeof fetch,typeof XMLHttpRequest,typeof process,typeof document,typeof java.ajax,typeof java.getCookie,typeof require].join(',')"}});
    assert_eq!(
        page("content", source, "hello").unwrap()["text"],
        "undefined,undefined,undefined,undefined,undefined,undefined,undefined"
    );
}

#[test]
fn timeouts_and_script_exceptions_never_turn_into_chapter_text() {
    for bad in [
        "@js:throw new Error(input)",
        "@js:document.body",
        "@js:java.ajax('x')",
        "<js>function invalid(</js>",
        "@webjs:document.body",
        "<js>result",
    ] {
        let result = page(
            "content",
            json!({"ruleContent":{"content":bad}}),
            "private test data",
        );
        assert_eq!(result, Err(SCRIPT), "{bad}");
    }
    let started = std::time::Instant::now();
    assert_eq!(
        page(
            "content",
            json!({"ruleContent":{"content":"@js:while(true){}"}}),
            "body"
        ),
        Err("书源脚本执行超时")
    );
    assert!(started.elapsed() < std::time::Duration::from_secs(5));
    assert_eq!(
        page(
            "content",
            json!({"ruleContent":{"content":"@js:result+' end'"}}),
            "body"
        )
        .unwrap()["text"],
        "body end"
    );
}

#[test]
fn pagination_receives_lists_and_the_original_chapter_boundary() {
    let data = r#"{"body":"🌙","parts":["one","two","three","next"]}"#;
    let rule = json!({"ruleContent":{"content":"$.body",
        "nextContentUrl":"$.parts[*]##^one$##first<JS>result.filter(x=>x!==nextChapterUrl).join('\\n')</JS>"}}).to_string();
    let result =
        parse_with_boundary("content", &rule, "https://books.test/read", data, "next").unwrap();
    assert_eq!(
        result,
        json!({"text":"🌙","nextUrl":"first","nextUrls":["first","two","three"]})
    );
    let source = json!({"ruleToc":{
        "chapterList":"$.parts[*]", "chapterName":"@js:result", "chapterUrl":"@js:result",
        "nextTocUrl":"@js:JSON.parse(result).parts.slice(1,3)"
    }});
    assert_eq!(
        page("toc", source, data).unwrap()["nextUrls"],
        json!(["two", "three"])
    );
    for bad in [
        "@js:[1,2]",
        "@js:({url:'one'})",
        "@js:",
        "<js>result",
        "@js:Array(4100).fill('a')",
    ] {
        let bad = json!({"ruleContent":{"content":"$.body","nextContentUrl":bad}});
        assert_eq!(page("content", bad, data), Err(SCRIPT));
    }
}

#[test]
fn script_limits_apply_to_input_results_and_async_work() {
    let source = |code| json!({"ruleContent":{"content":code}});
    assert_eq!(
        page("content", source("@js:result"), &"a".repeat(4194305)),
        Err(LARGE)
    );
    assert_eq!(
        page("content", source("@js:'a'.repeat(4194305)"), "b"),
        Err("书源脚本结果过大")
    );
    assert_eq!(
        page("content", source("@js:Promise.resolve('x')"), "b"),
        Err(SCRIPT)
    );
    assert_eq!(
        page("content", source("@js:result"), "恢复正常").unwrap()["text"],
        "恢复正常"
    );
}

#[test]
fn libraries_are_explicit_local_and_lazy() {
    let helpers = "function title(input) { return input.trim()+'篇'; }";
    for library in [helpers.to_owned(), json!({"clean":helpers}).to_string()] {
        let rule = json!({"jsLib":library,"ruleContent":{"content":"h1@text@js:title(result)"}});
        assert_eq!(
            page("content", rule, "<h1>海岛</h1>").unwrap()["text"],
            "海岛篇"
        );
    }
    let rule = json!({"jsLib":"while(true){}","ruleContent":{"content":"p@text"}});
    assert_eq!(
        page("content", rule, "<p>普通规则</p>").unwrap()["text"],
        "普通规则"
    );
    for library in [
        "https://scripts.test/lib.js".to_string(),
        json!({"main":"https://scripts.test/lib.js"}).to_string(),
    ] {
        let rule = json!({"jsLib":library,"ruleContent":{"content":"@js:result"}});
        assert_eq!(
            page("content", rule, "正文"),
            Err("书源脚本库不可用，请检查地址、校验值或网络")
        );
    }
    let rule = json!({"jsLib":"function title(s){return s;}", "ruleContent":{"content":"@js:typeof fetch+'|'+typeof title"}});
    assert_eq!(
        page("content", rule, "正文").unwrap()["text"],
        "undefined|function"
    );
    let other = json!({"ruleContent":{"content":"@js:typeof title"}});
    assert_eq!(page("content", other, "正文").unwrap()["text"], "undefined");
}

#[test]
fn large_catalogues_use_the_page_deadline_instead_of_counting_fields() {
    let fields = json!({"chapterList":"$.items[*]","chapterName":"@js:result.title;","chapterUrl":"@js:JSON.parse(result).link"});
    let items: Vec<_> = (0..16384)
        .map(|i| json!({"title":format!("潮汐{i}"),"link":format!("/chapter/{i}")}))
        .collect();
    let page_data = json!({"items":items}).to_string();
    let parsed = page("toc", json!({"ruleToc":fields}), &page_data).unwrap();
    assert_eq!(parsed["items"].as_array().unwrap().len(), 16384);
    assert_eq!(parsed["items"][4096]["url"], "/chapter/4096");
    assert_eq!(parsed["items"][16383]["name"], "潮汐16383");

    let single =
        json!({"items":[{"title":"原文","link":"xy","title.toUpperCase()":"误匹配"}]}).to_string();
    let mut rule = json!({"ruleToc":fields, "jsLib":"result.title='修订'"});
    assert_eq!(
        page("toc", rule.clone(), &single).unwrap()["items"][0]["name"],
        "修订"
    );
    rule["jsLib"] = json!("");
    rule["ruleToc"]["chapterName"] = json!("@js:result.title.toUpperCase()");
    assert_eq!(
        page("toc", rule, &single).unwrap()["items"][0]["name"],
        "原文"
    );
}
