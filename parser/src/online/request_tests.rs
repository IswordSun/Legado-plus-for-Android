// SPDX-License-Identifier: AGPL-3.0-only
//! Exercise the same wire format used by OnlineRequest without contacting a site.
use super::*;

const BASE: &str = "https://books.test/source";
fn plan(rule: Value, keyword: &str, page: i32) -> Result<Value> {
    parse(
        "request",
        &rule.to_string(),
        BASE,
        &json!({"key":keyword, "page":page,"search":true}).to_string(),
    )
}

#[test]
fn authored_js_library_and_headers_have_their_own_contexts() {
    let source = json!({
        "bookSourceUrl":BASE,"bookSourceName":"灯塔",
        "jsLib":"function title(x){return java.base64Decode(java.base64Encode(x));}",
        "searchUrl":"@js:var seen=1; java.toURL(source.getKey()).origin + '/find?q='+java.encodeURIComponent(title(key))+'&p='+page",
        "header":"<js>({'Accept-Language': source.getName() + (typeof seen)})</js>"
    });
    let out = plan(source, "C++ & 7", 2).unwrap();
    assert_eq!(
        out["link"],
        "https://books.test/find?q=C%2B%2B%20%26%207&p=2"
    );
    assert_eq!(out["headers"]["Accept-Language"], "灯塔undefined");
}

#[test]
fn legacy_parameters_are_values_and_paging_is_not_keyword_code() {
    let source = json!({"ruleSearchUrl":"/find?searchKey=searchKey&searchPage=searchPage&route=<first,next-{{page}}>&offset={{(page-1)*20}}"});
    let out = plan(source, "{{throw Error('literal')}}", 3).unwrap();
    assert_eq!(
        out["link"],
        "/find?searchKey={{key}}&searchPage=3&route=next-3&offset=40"
    );
    let out = plan(
        json!({"searchUrl":"/find?{{key}}={{key}}&{{page}}={{page}}"}),
        "x",
        1,
    )
    .unwrap();
    assert_eq!(out["link"], "/find?searchKey={{key}}&searchPage=1");
    let out = plan(
        json!({"searchUrl":"<js>'/find?q='+key+'&p={{page}}'</js>"}),
        "C++ {{7*2}} & <a,b>",
        2,
    )
    .unwrap();
    assert_eq!(out["link"], "/find?q={{key}}&p=2");
}

#[test]
fn post_json_quotes_only_bare_keywords_and_keeps_numeric_fields() {
    let out = plan(json!({"searchUrl":r#"/find,{"method":"POST","body":{"k":{{key}},"q":"{{ key }}","p":{{page}}}}"#}),"x",2).unwrap();
    let (_, body) = out["link"].as_str().unwrap().split_once(',').unwrap();
    let options: Value = serde_json::from_str(body).unwrap();
    assert_eq!(options["body"], json!({"k":"{{key}}","q":"{{key}}","p":2}));
}

#[test]
fn literal_option_js_gets_the_resolved_and_encoded_url_once() {
    let out = plan(
        json!({"searchUrl":r#"/find/{{key}},{"js":"result + '?p=' + page","charset":"utf-8"}"#}),
        "A/B?+#",
        4,
    )
    .unwrap();
    assert_eq!(
        out["link"],
        r#"https://books.test/find/A%2FB%3F%2B%23?p=4,{"charset":"utf-8"}"#
    );
}

#[test]
fn dated_headers_and_legacy_library_scopes_work_together() {
    let out=plan(json!({
        "searchUrl":"@js:with(javaImport){ stamp=java.timeFormatUTC(0,'yyyyMMdd-HHmm',28800000); '/'+stamp }",
        "header":"@js:JSON.stringify({'Accept-Language': java.encodeURI('A B+','gbk')})"
    }),"x",1).unwrap();
    assert_eq!(out["link"], "/19700101-0800");
    assert_eq!(out["headers"]["Accept-Language"], "A+B%2B");
}

#[test]
fn checks_can_read_responses_or_request_login_but_cannot_fetch() {
    let check = |script| {
        js::request::run(
            "loginCheck",
            &json!({"loginCheckJs":script}).to_string(),
            BASE,
            "intro:abc",
            Some(r#"{"code":200,"headers":[["Content-Type","text/plain"]]}"#),
            Default::default(),
        )
    };
    assert_eq!(check("result").unwrap(), json!({"body":"intro:abc"}));
    assert_eq!(check("if(result.url()===baseUrl && result.contentType()==='text/plain') result.body().slice(6)").unwrap()["body"],"abc");
    assert_eq!(
        check("source.login(); result").unwrap(),
        json!({"required":true})
    );
    for script in [
        "java.connect(baseUrl)",
        "Promise.resolve(result)",
        "throw Error('private')",
        "result.reply.url='https://other.test'; result",
        "''",
    ] {
        assert_eq!(check(script), Err(SCRIPT), "{script}");
    }
}

#[test]
fn helper_failures_do_not_leak_data_or_enable_form_calls() {
    for script in [
        "@js:java.post(baseUrl,'x')",
        "@js:source.getLoginInfoMap()",
        "@js:throw Error(key)",
        "@js:Promise.resolve('ok')",
    ] {
        assert_eq!(
            plan(json!({"searchUrl":script}), "personal", 1),
            Err(SCRIPT)
        );
    }
    assert_eq!(
        plan(json!({"searchUrl":"@js:while(true){}"}), "x", 1),
        Err("书源脚本执行超时")
    );
    assert_eq!(plan(json!({"searchUrl":"/x"}), "x", 0), Err(INVALID));
    assert_eq!(
        plan(json!({"searchUrl":"/x"}), &"x".repeat(1025), 1),
        Err(LARGE)
    );
}

fn stored_request(script: &str, state: &Value) -> Result<(String, Value)> {
    let local = js::state::Local::load(&state.to_string()).unwrap();
    let raw = json!({"searchUrl":format!("@js:{script}")}).to_string();
    let mut out = parse_scoped(
        "request",
        &raw,
        BASE,
        r#"{"key":"x","page":1,"search":true}"#,
        "",
        local.clone(),
    )?;
    local.publish(&mut out);
    let state = out.get("__scriptState").unwrap_or(state);
    Ok((out["link"].as_str().unwrap().to_owned(), state.clone()))
}

#[test]
fn state_is_opt_in_per_source_and_only_committed_on_success() {
    let empty = json!(["", "", ""]);
    let (_, a) = stored_request(
        r#"
        source.put('edition','west'); source.setVariable('blue');
        source.putVariable('letter','w'); java.put('count', 12);
        cache.putFile('index','three'); cache.put('sky','open');
        cache.putMemory('page',{name:'pier', number:3});
        cache.put('expired','bad',-1); '/ok'
    "#,
        &empty,
    )
    .unwrap();
    let read = r#"['/read',source.get('edition'),source.getVariable(),
        book.getVariable('letter'),java.get('count'), cache.getFile('index'),cache.get('sky'),
        (cache.getMemory('page')||{}).name,cache.get('expired')].join('/')"#;
    assert_eq!(
        stored_request(read, &a).unwrap().0,
        "/read/west/blue/w/12/three/open/pier/"
    );
    assert_eq!(stored_request(read, &empty).unwrap().0, "/read////////");
    assert_eq!(
        stored_request("cache.delete('sky'); throw Error('stop')", &a),
        Err(SCRIPT)
    );
    let mut restarted = a.clone();
    restarted[2] = json!("");
    assert_eq!(
        stored_request(read, &restarted).unwrap().0,
        "/read/west/blue/w/12/three/open//"
    );
    let (_, b) = stored_request(
        "source.putVariable('letter',null); cache.delete('sky'); cache.deleteMemory('page'); '/ok'",
        &a,
    )
    .unwrap();
    assert_eq!(
        stored_request(read, &b).unwrap().0,
        "/read/west/blue//12/three///"
    );
    assert!(js::state::Local::load("not an envelope").is_err());
}

#[test]
fn state_cannot_fill_the_host_or_override_login_helpers() {
    let empty = json!(["", "", ""]);
    let (status, stored) = stored_request(
        r#"
        const big='x'.repeat(65536);
        let results=[];
        for(let i=0;i<4;i++) results.push(source.putVariable('n'+i,big),cache.put('n'+i,big));
        results.push(cache.putFile('tooBig',big+'!'),source.setVariable(big+'!'));
        '/'+results.map(Number).join('');
    "#,
        &empty,
    )
    .unwrap();
    assert_eq!(status, "/1111110000");
    assert_eq!(stored_request(r#"
        '/'+source.get('n2').length+'/'+cache.get('n2').length+'/'+source.get('n3').length+'/'+typeof source.getLoginInfoMap
    "#,&stored).unwrap().0,"/65536/65536/0/undefined");
    let input = json!(["x".repeat(256 * 1024 + 1), "", ""]);
    assert!(js::state::Local::load(&input.to_string()).is_err());
}

#[test]
fn alias_and_private_headers_stay_out_of_page_scripts() {
    let rule = json!({
        "bookSourceUrl":"海岛",
        "jsLib":"function getHost(){return 'https://books.test'}",
        "searchUrl":"@js:getHost()+'/find/'+(source.getLoginHeader()||'anonymous')",
        "header":"@js:({'X-Reader':source.getLoginHeader()||'guest', 'X-Device':java.androidId()})"
    });
    let meta =
        |stage, body: &str| js::request::source_metadata(stage, &rule.to_string(), BASE, body);
    assert_eq!(
        meta("sourceHost", "").unwrap(),
        json!({"origin":"https://books.test"})
    );
    let grant = r#"{"value":"fiction","device":"local"}"#;
    assert_eq!(
        meta("privateHeader", grant).unwrap(),
        json!({"headers":{"X-Reader":"fiction","X-Device":"local"}})
    );
    assert_eq!(
        meta("privateHeader", r#"{"value":"","device":"local"}"#),
        Err(INVALID)
    );
    let public = plan(rule, "sample", 1).unwrap();
    assert_eq!(public["link"], "https://books.test/find/anonymous");
    assert_eq!(public["headers"]["X-Reader"], "guest");
}

#[test]
fn helper_conversion_preserves_unicode_and_scoped_device() {
    let snapshot = json!(["", "", "", "reader7"]);
    let (out, next) = stored_request(
        r#"
        '/'+[java.androidId(), java.deviceID(), java.t2s('閱讀'), java.s2t('阅读'),
        java.hexDecodeToString('e6b5b7e5b29b'), java.hexDecodeToString('not hex')].join('/')
    "#,
        &snapshot,
    )
    .unwrap();
    assert_eq!(out, "/reader7/reader7/阅读/閱讀/海岛/");
    assert_eq!(snapshot, next);
}

fn inline(script: &str, call: impl Fn(&str) -> Result<String> + 'static) -> Result<Value> {
    let state = js::state::Local::load(r#"["","",""]"#).unwrap();
    state.connect(call);
    let rule = json!({"ruleContent":{"content":format!("@js:{script}")}});
    let parsed = parse_scoped(
        "content",
        &rule.to_string(),
        "data:contentUrl;base64,e30=",
        "7b7d",
        "",
        state.clone(),
    );
    state.finish(parsed)
}

#[test]
fn dependent_requests_resume_without_replaying_prior_steps() {
    let calls = std::rc::Rc::new(std::cell::RefCell::new(Vec::new()));
    let recorded = calls.clone();
    let result=inline(r#"source.put('state','甲');
        const next=java.post('https://books.test/start','seed').body();
        const reply=java.get('https://books.test/'+next);
        const parts=java.ajaxAll(['a','b']);
        java.ajax(reply.body())+source.get('state')+parts[0].body()+parts[1].body()"#,move|raw|{
        let msg:Value=serde_json::from_str(raw).unwrap();
        let mut calls=recorded.borrow_mut();
        let step=calls.len();
        calls.push(msg);
        Ok(json!({"body":(["ticket","endpoint","一","二","灯塔"][step]),"code":200,"headers":[],"cookies":[]}).to_string())
    }).unwrap();
    assert_eq!(result["text"], "灯塔甲一二");
    assert!(result["__scriptState"].is_array());
    let calls = calls.borrow();
    assert_eq!(calls.len(), 5);
    assert_eq!(calls[0]["body"], "seed");
    assert_eq!(calls[1]["url"], "https://books.test/ticket");
    assert_eq!(calls[4]["url"], "endpoint");
}
#[test]
fn partial_request_sequences_never_publish_results() {
    assert!(
        inline("try{java.ajax('/bad')}catch(e){}; 'partial'", |_| Err(
            SCRIPT
        ))
        .is_err()
    );
    assert!(inline("java.ajaxAll(Array(9).fill('/a'))", |_| Ok(
        r#"{"body":"ok"}"#.into()
    ))
    .is_err());
    assert!(inline("java.ajax('x'.repeat(140000))", |_| unreachable!()).is_err());
    assert_eq!(
        inline("'plain'", |_| unreachable!()).unwrap()["text"],
        "plain"
    );
}

#[test]
fn legacy_login_helpers_are_loaded_only_when_the_rule_requests_them() {
    let source = json!({
        "bookSourceUrl":BASE,
        "loginUrl":"let route='shore';\nfunction trimTitle(name) {const s=name.trim(); return s+'!'}",
        "searchUrl":"@js:eval(String(source.loginUrl));\nlet route=route+'-2';\n'/'+route+'/'+trimTitle(key)",
        "header":"@js:({'X-Has-Helper':typeof trimTitle})",
        "ruleContent":{"content":"@js:eval(source.loginUrl); trimTitle(result)"}
    });
    let request = plan(source.clone(), "east", 1).unwrap();
    assert_eq!(request["link"], "/shore-2/east!");
    assert_eq!(request["headers"]["X-Has-Helper"], "undefined");
    let out = parse("content", &source.to_string(), BASE, "西岸").unwrap();
    assert_eq!(out["text"], "西岸!");
    let never = json!({"loginUrl":"throw Error('unrequested')","searchUrl":"@js:'/plain'"});
    assert_eq!(plan(never, "x", 1).unwrap()["link"], "/plain");
    let no_form = json!({
        "loginUrl":"function submit(){return source.getLoginInfoMap().get('secret')}",
        "searchUrl":"@js:eval(source.loginUrl); submit()"
    });
    assert_eq!(plan(no_form, "x", 1), Err(SCRIPT));
}

#[test]
fn paced_requests_keep_real_delay_and_bounded_script_execution() {
    let source = |code| json!({"searchUrl":format!("@js:{code}")});
    let request = source("var t=Date.now(); while(Date.now()-t<650){}; '/search'");
    let start = std::time::Instant::now();
    assert_eq!(plan(request, "abc", 1).unwrap()["link"], "/search");
    assert!(start.elapsed() >= std::time::Duration::from_millis(640));
    for code in ["while(true){}", "while(Date.now()>0){}"] {
        assert!(matches!(plan(source(code), "abc", 1), Err("书源脚本执行超时")));
    }
}

#[test]
fn detail_replays_only_the_declared_decorator_on_the_same_origin() {
    let make = |link: &str, lib: &str| {
        let rule = json!({"ruleSearch":{"bookUrl":r#"<js>"https://books.test/item?id="+result.get("id")+"@js:result=make(result)"</js>"#},"jsLib":lib});
        parse("request",&rule.to_string(),BASE,&json!({"page":1,"detail":link}).to_string())
    };
    let good="https://books.test/item?id=42@js:result=make(result)";
    let library="function make(x){return x+'&view=full'}";
    assert_eq!(make(good,library).unwrap()["link"],"https://books.test/item?id=42&view=full");
    assert!(make(&good.replace("42","42&x=1"),library).is_err());
    assert!(make(&good.replace("make(result)","result"),library).is_err());
    assert!(make(good,"function make(){return 'https://other.test/path'}").is_err());
}

#[test]
fn quoted_json_id_detail_must_still_match_the_literal() {
    let rule = json!({"ruleSearch":{"bookUrl":"<js>'https://books.test/work/{{$.id}}@js:result=page(result)'</js>"},
        "jsLib":"function page(u){return u+'?html=1'}"});
    let make = |s: &str| parse("request",&rule.to_string(),BASE,&json!({"page":1,"detail":s}).to_string());
    let url="https://books.test/work/123@js:result=page(result)";
    assert_eq!(make(url).unwrap()["link"],"https://books.test/work/123?html=1");
    for invalid in [url.replace("123","../other"),url.replace("123","1&a=2"),
            url.replace("books.test","else.test"),url.replace("page(result)","result")] {
        assert!(make(&invalid).is_err());
    }
}
