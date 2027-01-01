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

#[test]
fn continued_content_keeps_catalogue_links_separate_from_page_url() {
    let raw = json!({"ruleContent":{
        "content":"@js:[book.bookUrl,book.tocUrl,chapter.url,chapter.title,chapter.index,baseUrl].join('|')",
        "nextContentUrl":"@js:nextChapterUrl",
    }}).to_string();
    let fields = json!({"bookUrl":"book","tocUrl":"toc","url":"first","title":"序","index":0,"next":"two"});
    let result = parse_with_boundary("contentPage", &raw, "https://books.test/part2",
        "ignored", &fields.to_string()).unwrap();
    assert_eq!(result["text"], "book|toc|first|序|0|https://books.test/part2");
    assert_eq!(result["nextUrl"], "two");
    assert!(parse_with_boundary("contentPage", &raw, "", "", "{}").is_err());
}

#[test]
fn returned_api_diagnostic_is_not_a_chapter() {
    let rule = json!({"jsLib":"function issue(s){return '接口错误 code='+s;}",
        "ruleContent":{"content":"@js:issue(result)"}});
    for code in ["undefined {}", "null", "-2", "503 private body"] {
        assert_eq!(page("content", rule.clone(), code), Err(SCRIPT));
    }
    let plain = json!({"ruleContent":{"content":"@js:result"}});
    let text = "接口错误 code=503 是一个例子";
    assert_eq!(page("content", plain, text).unwrap()["text"], text);
}

#[test]
fn chapter_envelopes_require_success_and_preserve_json_text() {
    let rule = json!({"ruleContent":{"content":"@js:JSON.parse(result)"}});
    for body in [r#"{"code":0,"data":{"content":"晨风"}}"#, r#"{"code":"200","body":"晨风"}"#] {
        assert_eq!(page("content",rule.clone(),body).unwrap()["text"],"晨风");
    }
    for body in [r#"{"code":429,"message":"稍后再试"}"#, r#"{"code":0,"data":{}}"#, r#"{"code":403,"data":{"text":"暂不可读"}}"#,r#"{"data":{"success":false,"body":"错误"}}"#] {
        assert!(page("content",rule.clone(),body).is_err());
    }
    let raw=r#"{"text":"这是正文中的示例"}"#;
    assert_eq!(page("content",json!({"ruleContent":{"content":"@js:result"}}),raw).unwrap()["text"],raw);
}

#[test]
fn public_batch_matches_original_chapter_not_landed_page() {
    let raw = json!({"ruleContent":{"content":"@js:JSON.parse(result)"}}).to_string();
    let fields = json!({"bookUrl":"book","tocUrl":"toc","url":"https://books.test/read?x=7890123456789012345",
        "title":"序","index":0,"next":"two"}).to_string();
    let read = |data:Value| parse_with_boundary("contentPage",&raw,"https://books.test/other",
        &json!({"code":0,"data":data}).to_string(),&fields);
    let batch=json!({"other":{"content":"其他章节"},"7890123456789012345":{"code":0,"content":"<p>晨风</p>"}});
    assert_eq!(read(batch.clone()).unwrap()["text"],"晨风");
    assert_eq!(read(json!(batch.to_string())).unwrap()["text"],"晨风");
    assert_eq!(read(json!({"items":[{"item_id":7890123456789012344u64,"html":"其他章节"},
        {"item_id":7890123456789012345u64,"html":"<p>晨风</p>"}]})).unwrap()["text"],"晨风");
    for bad in [json!({"other":{"content":"其他章节"}}),
        json!({"7890123456789012345":{"code":403,"content":"无权访问"}}),
        json!({"7890123456789012345":{"encrypted":true,"content":"不显示"}})] {
        assert!(read(bad).is_err());
    }
}

#[test]
fn reader_response_checks_item_identity_and_access_before_text() {
    let source = json!({"ruleContent":{"content":"@js:JSON.parse(result)"}}).to_string();
    let url = "https://books.test/reader/7509794303779015704";
    let read = |data: Value| parse_with_boundary("contentPage", &source, url,
        &json!({"code":0,"data":data}).to_string(), &json!({"url":url,"title":"序章","bookUrl":"book","tocUrl":"toc","index":0,"next":"two"}).to_string());
    let chapter = json!({"itemId":"7509794303779015704","isChapterLock":false,
        "needPay":0,"content":"<p>一帆</p><p>二帆</p>"});
    let envelope = json!({"chapterData":chapter, "fmReadEnable":true});
    assert_eq!(read(envelope.clone()).unwrap()["text"], "一帆\n二帆");
    assert_eq!(read(json!(envelope.to_string())).unwrap()["text"], "一帆\n二帆");
    assert!(read(json!({"chapterData":{"itemId":7509794303779015705u64,"content":"下一章"}})).is_err());
    for flag in ["isChapterLock", "needPay", "encrypted", "compress_status"] {
        let mut locked = envelope.clone();
        locked["chapterData"][flag] = json!(1);
        assert!(read(locked).is_err());
        assert!(read(json!({(flag):true,"chapterData":chapter})).is_err());
    }
}

#[test]
fn nested_public_reader_preserves_paragraphs_after_inner_divs() {
    let source = json!({"ruleContent":{"content":"@css:.reader p@text@js:String(result)"}});
    let html = r#"<div class="reader"><div><div>书名</div>
        <p>朝雨初停。</p><div><p>江上有帆。</p></div>
        <p>薄雾渐散。</p></div></div><footer><p>下一章</p></footer>"#;
    let chapter = page("content", source, html).unwrap();
    assert_eq!(chapter["text"], "朝雨初停。\n江上有帆。\n薄雾渐散。");
}

#[test]
fn field_book_scope_survives_detail_without_becoming_source_state() {
    let spec = json!({
        "ruleSearch":{"bookList":"$.items","name":"$.name@put:{id:$.id}","bookUrl":"{{baseUrl}}/read/@get:{id}"},
        "ruleBookInfo":{"name":"$.title","tocUrl":"{{baseUrl}}/chapters/@get:{id}"},
        "ruleToc":{"chapterList":"$.chapters","chapterName":"name",
            "chapterUrl":"@js:book.bookUrl+'/volume/@get:{id}/'+src.uid",
            "volGroup":"$..volume","updateTime":"{{java.timeFormat(java.getString('$..modified')*1000)}}"}
    });
    let hits=page("search",spec.clone(),r#"{"items":[{"id":"123","name":"同名书"},{"id":"456","name":"同名书"}]}"#).unwrap();
    for index in [1,0,1] {
        let row=&hits["items"][index];
        let id=if index==0 {"123"} else {"456"};
        let url=row["bookUrl"].as_str().unwrap();
        assert_eq!(url,format!("https://books.test/search/read/{id}"));
        let context=json!({"bookUrl":url,"fields":row["__bookFields"]});
        let info=parse_with_boundary("infoPage",&spec.to_string(),url,r#"{"title":"同名书"}"#,&context.to_string()).unwrap();
        assert_eq!(info["tocUrl"],format!("{url}/chapters/{id}"));
        assert_eq!(info["__bookFields"]["id"],id);
        let toc_context=json!({"bookUrl":url,"tocUrl":info["tocUrl"],"fields":info["__bookFields"]});
        let toc=parse_with_boundary("tocPage",&spec.to_string(),url,
            r#"{"chapters":[{"name":"章一","uid":"44","volume":"卷一","modified":1600000000}]}"#,
            &toc_context.to_string()).unwrap();
        let chapter=&toc["items"][0];
        assert_eq!(chapter["url"],format!("{url}/volume/{id}/44"));
        assert_eq!(chapter["volume"],"卷一");
        assert!(chapter["updateTime"].as_str().unwrap().starts_with("2020/09/"));
        assert!(toc.get("__scriptState").is_none());
    }
}

#[test]
fn field_templates_preserve_quoted_data_and_never_replay_a_selector() {
    let rule=json!({"ruleSearch":{"bookList":"$.items","name":"name@put:{id:$.id}",
        "bookUrl":"@js:'https://books.test/book/{{$.id}}'",
        "intro":"<js>String(src.name)+'|'+String(JSON.parse(src).id)</js>",
        "kind":"@get:{id}"}});
    let trap=r#"z' + (function(){ throw Error('not code') })() + '{{$.name}}@get:{id}"#;
    let hits=page("search",rule,&json!({"items":[{"name":"春","id":trap},{"name":"秋","id":"408"}]}).to_string()).unwrap();
    let rows=&hits["items"];
    assert_eq!(rows[0]["bookUrl"],format!("https://books.test/book/{trap}"));
    assert_eq!(rows[0]["kind"],trap);
    assert_eq!(rows[0]["intro"],format!("春|{trap}"));
    assert_eq!(rows[1]["bookUrl"],"https://books.test/book/408");
    assert_eq!(rows[1]["kind"],"408");
}

#[test]
fn xpath_rows_use_legacy_css_on_the_current_node_only() {
    let rule=json!({"ruleToc":{"chapterList":"//ul/li","chapterName":"tag.a.0@text","chapterUrl":"tag.a.0@href"}});
    let result=page("toc",rule,"<ul><li><a href='/1'>清风</a></li><li><a href='/2'>拂面</a></li></ul>").unwrap();
    assert_eq!(result["items"][0]["name"],"清风");
    assert_eq!(result["items"][1]["url"],"/2");
}

#[test]
fn optional_host_imports_do_not_break_public_html_rows() {
    // No JVM objects or lookup hooks. An alias alone is fine, its use must fail.
    let spec = json!({
        "jsLib": "var Optional = Packages.java.util.Arrays;",
        "ruleSearch":{
            "bookList":"@js:JSON.parse(src.match(/data-row='([^']+)'/)[1]).map(r=>JSON.stringify(r))",
            "name":"$.name","bookUrl":"$.url"
        },
        "ruleBookInfo":{
            "name":"@js:src.match(/<script id='record' type='text\\/plain'>([^<]+)</)[1]",
            "author":"@js:typeof Optional"
        },
        "ruleToc":{"chapterList":"@js:[JSON.stringify({n:'春天',u:'/c1'}),{n:'夏天',u:'/c2'}]",
                   "chapterName":"$.n","chapterUrl":"$.u"}
    });
    let rows=page("search",spec.clone(),r#"<div data-row='[{"name":"读书","url":"/b"}]'></div>"#).unwrap();
    assert_eq!(rows["items"][0]["name"],"读书");
    assert_eq!(rows["items"][0]["bookUrl"],"/b");
    let info=page("info",spec.clone(),"<script id='record' type='text/plain'>读书</script>").unwrap();
    assert_eq!(info["name"],"读书");
    assert_eq!(info["author"],"undefined");
    let chapters=page("toc",spec.clone(),"<p>目录</p>").unwrap();
    assert_eq!(chapters["items"][0]["name"],"春天");
    assert_eq!(chapters["items"][1]["url"],"/c2");
    let mut bad=spec;
    bad["ruleBookInfo"]["name"]=json!("@js:Optional.toString()");
    assert!(page("info",bad,"<p>详情</p>").is_err());
}

#[test]
fn a_selected_detail_scope_does_not_expose_the_outer_html() {
    let rule=json!({"ruleBookInfo":{"init":"section","name":"@js:src.includes('ignore')?'wrong':'ok'"}});
    let book=page("info",rule,"<h1>ignore</h1><section><b>only this</b></section>").unwrap();
    assert_eq!(book["name"],"ok");
}

#[test]
fn a_text_constant_in_the_library_does_not_block_plain_chapters() {
    let spec = json!({
        "jsLib": r#"
            var u = CryptoJS.enc.Utf8, label = u.parse('书a🌊末');
            if (label.sigBytes !== 11 || label.toString() !== 'e4b9a661f09f8c8ae69cab' ||
                label.toString(u) !== '书a🌊末' || typeof CryptoJS.AES !== 'undefined')
                throw Error('text encoding');
        "#,
        "ruleContent": {"content": "@js:u.stringify(label) + JSON.parse(src).text"}
    });
    let body = page("content", spec, r#"{"text":"中的一句话"}"#).unwrap();
    assert_eq!(body["text"], "书a🌊末中的一句话");
    let fresh = json!({"ruleContent":{"content":"@js:'isolated ' + typeof CryptoJS"}});
    assert_eq!(page("content",fresh,"test").unwrap()["text"], "isolated undefined");
    let own = json!({
        "jsLib":"var CryptoJS = CryptoJS || {enc:{Utf8:{name:'自己的实现'}}};",
        "ruleContent":{"content":"@js:CryptoJS.enc.Utf8.name"}
    });
    assert_eq!(page("content",own,"test").unwrap()["text"], "自己的实现");
}
