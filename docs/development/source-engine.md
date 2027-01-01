# 书源引擎与共享代码

[文档目录](../README.md) · [项目首页](../../README.md)

在安卓仓库根目录运行本页命令。同步规则时，默认两个仓库在同一层，目录名分别为 `Legado-plus-for-Android` 和 `Legado-plus-for-Kindle`。

## 跨端书源解析

安卓与 Kindle 共用 HTML、CSS、XPath、JSONPath、组合选择器、正则适配、列表处理、脚本数据转换、登录表单、请求模板和变量接口。安卓通过私有管道传入搜索、详情、目录或正文的响应。脚本只取自导入的规则。导入、书源管理和 WebDAV 合并不会执行解析脚本。

- 支持 `@js:`、`js:`、`<js>…</js>` 和书源自带的 `jsLib` 函数。列表可以用 `$.items[*]@js:result.filter(r => r.keep)`，行字段可用 `@js:result.title` 或 `@js:result.select('a').text()`。可用 `java.getString`、`java.getElements` 等选择器。每个字段使用独立的脚本环境。
- 分页规则直接写脚本时，`result` 是原始响应。先写选择器时，`result` 是匹配到的地址数组。允许返回单个地址、以换行分隔的地址、字符串数组或空值。正文分页可读取 `nextChapterUrl`。第一页列出多个有效地址时，按顺序读取并去重。只有一个地址时，继续沿下一页链接取内容。正文页全部成功后才写缓存。
- 可以在书源的搜索模板和请求头中使用内联脚本、旧版变量占位和 URL 选项。支持编码转换、日期、摘要和地址处理等常用辅助方法。应用负责校验脚本生成的参数、检查目标地址并发出请求。网页返回的地址、搜索词和输入值均按数据处理。
- 对于以名称作为标识的表单书源，可用内联库的 `getHost()` 指定同源 HTTPS 站点。提交前页面会显示目标站点。脚本里的 `java.androidId()` 和 `java.deviceID()` 返回同一本机代号，按书源版本和本机账号隔离。表单用字符串形式保存的登录凭据只交给该规则的私有请求头生成步骤。搜索词、解析结果和普通变量不会获得这项凭据。
- 详情、目录或章节可使用短小的 `data:…;base64,…` 链接表示 UTF-8 JSON 对象。解析脚本可用 `java.hexDecodeToString` 读取参数。应用按顺序执行同站请求，可跟随同站跳转，拒绝跨站提交与跨站跳转。分享链接预览不能发起脚本请求。
- 两端共用登录失效判断。HTTP 200 的内容只有符合精简错误格式（`code` 为 401、有消息、没有有效数据）才直接提示登录。正文和标题中出现登录字样不会触发。规则也可通过 `loginCheckJs` 处理响应。
- 旧书源可以用 `eval(String(source.loginUrl))` 显式加载写在登录脚本里的公共函数。普通解析过程不会因此获得表单输入或登录权限。
- 普通脚本可以用 `source.get`、`source.put`、`source.getVariable`、`source.putVariable`、`java.get`、`java.put` 传递书源变量，也可以用 `cache` 的普通、文件及内存接口。按本机账号和书源版本隔离。变量与持久缓存加密保存在本机，内存缓存可被回收。成功登录、清除登录或移除书源后清理对应变量。不要用普通变量保存登录数据。
- 安卓端用 QuickJS 在独立解析进程处理响应和表单。表单与普通字段分开执行。仅提交表单后，表单脚本可请求宿主访问同源登录接口或请用户填写验证码。普通脚本无法直接发起网络请求、读取浏览器会话或调用手机系统接口。解析脚本依赖宿主提供的接口，不能调用完整浏览器。
- 安卓单段脚本最多 64 KiB，合并后的脚本库最多 512 KiB，脚本的单项输入和输出最多 4 MiB，脚本堆最多 16 MiB。单次执行最多 500 毫秒，从本页第一次执行脚本起，目录页最多 10 秒，其他页面最多 4 秒。普通选择器不启动脚本解释器。

同一书源可以按搜索响应的最终网址切换解析规则。有 `ruleBookInfo` 且 `bookUrlPattern` 完整匹配时，按详情页返回一条结果，不继续翻页。普通关键字仍由 `ruleSearch` 解析，搜索服务和作品页可位于不同站点。作品编号应保留为字符串，以免在脚本里损失精度。

公开段评的地址模板支持从 0 开始的 `{{offset}}`。JSON 段评可以用 `detailHasMoreRule` 和 `detailTotalRule` 从响应根节点读取末页标志和总数。详见 [Kindle 版评论解析规则](https://github.com/IswordSun/Legado-plus-for-Kindle/blob/main/docs/评论解析规则.md)。两端测试可在 Kindle 仓库运行 `tests/android_source_lookup.py`，使用本地生成的虚构数据。

独立构建使用 `parser/shared/engine`。修改共享规则时先改 Kindle 工程的 `engine`，再用下列命令同步并检查。只检查时省略第一行。脚本只处理[共享文件清单](../../parser/sync-rules.py)中列出的文件，包含书源脚本的简繁转换表和来源说明。

```sh
python3 parser/sync-rules.py ../Legado-plus-for-Kindle --update
python3 parser/sync-rules.py ../Legado-plus-for-Kindle
```

在安卓工程运行本机解析器测试。将 `KINDLE_ROOT` 改为 Kindle 工程的绝对路径可验证另一个构建入口。

```sh
cd parser
export KINDLE_ROOT="$PWD/shared"
export PLUS_NATIVE="$PWD/../.build/parser/host"
export CARGO_TARGET_DIR="$PWD/../.build/parser/target"
bash build-native.sh host "$PLUS_NATIVE" "$KINDLE_ROOT"
cargo test --locked
```

## 外部脚本、连续请求与网页授权

以下是虚构书源的配置片段。站点地址和校验值都需替换。授权流程由书源服务端发起并完成，客户端不代换授权码。已有的同站登录可以继续使用原来的 `loginUrl`。

```json
{
  "bookSourceUrl": "https://reader.example.org",
  "loginUrl": "/sign-in",
  "enabledCookieJar": true,
  "loginWebAuth": {
    "providers": ["https://identity.example.org", "https://consent.example.org"],
    "callback": "/callback",
    "check": "/account"
  },
  "jsLib": [
    {"url": "/assets/common.js"},
    {"url": "https://cdn.example.org/tools.js", "sha256": "<脚本原始字节的 SHA-256，共 64 个十六进制字符>"}
  ]
}
```

### 脚本依赖

- 需要脚本时才加载 `jsLib`。可用内联代码、单个 HTTPS 地址、旧式字典或按顺序执行的数组。依赖有先后顺序时请用数组。书源同步会保留 `jsLib` 和 `loginUi` 原有的数组、对象或字符串类型。`{"url":"/assets/common.js"}` 从书源站点根目录解析。跨站依赖须提供 SHA-256，也可写成 `https://cdn.example.org/tools.js#sha256=…`。
- 只从可信来源导入规则。库文件单独匿名下载，不携带登录信息，不跟随重定向。最多 8 个外部文件，每个最多 256 KiB，合并后的脚本库最多 512 KiB。任一依赖失败时整段停止。缓存读取时重新核对内容摘要。更新已固定摘要的文件时，请同时更新规则里的摘要。
- 搜索、详情、目录或正文脚本可连续调用 `java.get`、`java.post`、`java.head`、`java.connect`、`java.ajax` 或 `java.ajaxAll`。同一次调用中的局部变量和请求结果会保留。`ajaxAll` 按输入顺序返回响应对象，每一项单独计数。普通解析每次最多 8 个脚本请求，单次响应体最多 4 MiB。按解码后正文的 UTF-8 大小累计，每次解析最多 8 MiB。登录表单使用独立的交互流程。
- 先用 `code()` 或 `isSuccessful()` 判断可选资源。批量请求里的 404 可以跳过。服务器返回 503 后停止后续请求，重试从新的一次操作开始。搜索地址的可选探测若未收到响应，可按 `code() === 0` 选择本地备用地址。中断的目录和章节不覆盖已保存的完整内容。

### 网页授权

1. 书源从自己的 HTTPS 登录页发起跳转。`providers` 提供一到四个精确的授权站点，包含非默认端口。首次跳转须带本次 `state`。如果使用 `redirect_uri`，它必须等于书源站的完整回调地址。
2. 用户核对当前站点后确认。授权站之间各自使用临时会话。最后通过 GET 返回书源定义的 `callback`，查询参数须含授权码 `code` 和相同的 `state`。不接受令牌回传、通配站点或跨站转发登录表单。
3. 书源服务端建立自己的会话。客户端随后访问同站的 `check`，须收到 HTTP 200 与 `{"authenticated":true}`。取消、拒绝、验证失败均保留已有登录。手机和 Kindle 分别登录，WebDAV 只同步书源规则。
4. 安卓使用系统 WebView。Kindle 支持可呈现的登录表单和确认页。站点只有浏览器专用组件、缺少可用的回调或状态检查接口时，仍可能无法完成登录。

### 登录过期和恢复

搜索、详情、目录或正文的首次同站 GET 返回 HTTP 401，或 HTTP 200 携带明确的 401 错误对象时，客户端可以恢复本机登录。正常正文中的数字、提示语和带有效数据的响应不会触发这一步。

- 普通书源须由原站替换本次请求已有的、仍适用于该地址的 Cookie。新增偏好设置或重复发送原值不能触发重试。
- 声明 `loginWebAuth` 的书源，由客户端访问同站的 `check`。接口须直接返回 HTTP 200 和 `{"authenticated":true}`，可以随响应更新会话。登录页、回调和第三方授权页不会自动重开。
- 满足恢复条件后只重新读取一次原地址。不会自动重填密码、重复提交 POST、跳过验证码，或把受限请求发到别的域名。状态检查否认登录或恢复后再次收到明确的 401 时，登录入口会重新出现。状态接口超时、服务故障或响应格式错误时，保留原登录供稍后重试。
- 没有可用的续期方式时，仍需在当前设备完成登录。书源规则和登录状态分开管理，设备间不传递登录 Cookie。

安卓在后台确认登录失效后，先保存本机登录记录的移除结果，再提示用户。回归时需在提示出现后立即结束应用进程，重新打开书源管理，确认入口回到「登录」。单纯的登录取消、网络中断或状态服务故障应保留已有登录。书源脚本要求用户确认时，正文中恰好出现 401 也不能自行重发请求。

### 脚本编译

程序只在当前进程中复用内置辅助脚本的 QuickJS 编译结果。每次执行都会在当前上下文重新初始化对象和变量。书源规则、外部脚本库和网页不能提供字节码，退出进程后缓存随之释放。
