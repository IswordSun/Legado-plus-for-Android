# 本机测试与跨设备联测

[文档目录](../README.md) · [项目首页](../../README.md)

## 主机检查

先按[构建说明](README.md)准备工具链。在安卓项目根目录执行 `bash scripts/check.sh --plus`，或用 `bash scripts/check.sh` 单独检查书源助手。

要对照 Kindle 的 TXT 解析结果，将 `WORKER` 指向本机可执行的 Kindle 主机工作进程，再运行 `python3 -B scripts/test-txt.py "$WORKER"`。测试使用临时目录和生成的文本。

## 传书测试

在安卓工程根目录用 JDK 21 运行本机协议测试。

```sh
test_dir=$(mktemp -d)
javac -encoding UTF-8 --release 17 -d "$test_dir" app/src/main/features/wifi/org/legado/plus/WifiTransferServer.java app/src/test/java/org/legado/plus/WifiTransferServerTest.java
java -cp "$test_dir" org.legado.plus.WifiTransferServerTest
```

将 `--plus-lab` 构建的测试应用安装到专用的 `LegadoLab` 后，可在 Kindle 工程根目录运行 `python3 -B tests/android_wifi_transfer.py`。脚本只会重置模拟器上的实验应用，接收地址固定使用回环网卡，结束时撤下本次转发。

## 跨设备联测

本节使用维护者工作区内额外的 Kindle 测试脚本，独立构建无需这些脚本。

本机离线联测使用独立的 `org.legado.plus.lab`。只在隔离的 LegadoLab 一次性模拟器上运行，保持飞行模式和回环转发。实验入口及本机证书不进入正式源集。以下操作针对全新测试数据，详见助手联测说明（`tests/browser-login.md`）。

```sh
bash scripts/check.sh --plus-lab
adb -s emulator-5576 install -r -t .build/android-plus/lab/loopback.apk
python3 -B ../Legado-plus-for-Kindle/tests/android_plus_ui.py
```

### 书源与登录

以下各组联测命令都在同级 Kindle 工程根目录运行。从安卓工程根目录执行一次 `cd ../Legado-plus-for-Kindle` 即可。使用上述隔离模拟器及 `KL_PLUS_LAB=1`，每次运行前会清空测试应用数据。脚本只使用临时样站和虚构账号。

- `tests/android_source_engine.py --host --worker "$WORKER"` 仅在本机回放 HTML 和 JSON 两组规则。替换成 `--ports "$PW2" "$KPW3" "$KV" --key "$LAB_KEY" --worker "$ARM_WORKER"` 可联测安卓和三台隔离 Kindle。脚本核对规则原文、手机退出后的独立取书、目录与正文分页、中途失败恢复和四端离线重开。所有地址和账号都来自临时测试服务。
- `tests/android_source_login_engine.py` 和 `tests/android_search_templates.py` 支持上面的本机或四端参数，验证登录、取消、重新登录失败、设备间隔离、持久变量、编码及分页。
- `tests/android_login_steps.py --android` 从搜书页进入分步登录。三台 Kindle 使用四端参数并指定 `--ui` 和 `--font`，检查原生表单、验证码错误重试、返回和超时。
- `tests/android_source_authorization.py --android` 使用四个回环站点，验证连续两站授权、回调校验、取消、原会话保留、正文依赖请求中途失败及重试。加 `--chain` 检查脚本缓存损坏和重新下载，加 `--form` 检查含外部库的分步表单。请只在专用测试应用运行。用 `--ports "$PW2" "$KPW3" "$KV"` 替代 `--android` 可在三台临时 Kindle 上重复测试，需按 Kindle 工程的 `tests/browser-login.md` 准备测试证书和工作进程。以 `--ports` 配合 `--sync` 还可复测安卓授权、书源规则同步到三台 Kindle 和 KV 停用后回传。
- `tests/android_aggregate_engine.py --sample "$SAMPLE"` 使用本地提供的聚合规则，在安卓模拟器验证同名书、登录失效、在线阅读、下载和离线重开。追加四端参数可在手机测试应用关闭后复测三台 Kindle。只用隔离模拟器、回环地址与虚构账号，仓库不附带第三方书源。

### 换源与版本选择

- `tests/android_switch_replay.py` 使用与下方五端联测相同的参数，核对重名章、往返换源、插章、位置冲突、各版本批注与 KV 回传的未缓存章节。
- `tests/android_batch_switch_replay.py` 使用相同的五端参数，验证混合结果、未读状态、版本同步、离线切回与各版本的独立批注。
- `tests/android_batch_switch_ui.py` 操作分组多选、书源搜索、取消、窗口缩放、停止和重试。
- `tests/android_batch_switch_edges.py` 检查本地书混选、未确认的云端位置、纯云端未读与最近阅读。`tests/android_batch_switch_guard.py` 检查跨页重名和已关联版本的损坏目录。
- `tests/android_editions_replay.py` 使用相同的五端参数，验证 Kindle 发起换源、安卓清空后恢复、条件写入重试和离线并发选择。
- `tests/android_editions_ui.py` 从恢复的书架打开「已关联版本」，验证预览只取目录，确认后才读正文。
- `tests/android_editions_conflicts.py` 模拟两台设备分别从不同版本发起换源、云端在写入前改变和异常版本列表。验证保留两边的选择，同时让无关书籍继续同步。
- `tests/android_switch_edges.py` 检查书源删除、详情作者不符、重复段落、同章下载竞争和云端进度确认。
- `tests/android_switch_ui.py` 从书架长按进入，验证手选取消、横竖屏、失败重试、离线切回及打开云端位置。

### 书架、追更与在线阅读

- `tests/android_shelf_view_ui.py` 和 `tests/android_shelf_scope_ui.py` 检查筛选、作者查找、组内范围、多选、账号切换及小屏横竖屏。 `tests/android_shelf_detail_ui.py` 核对同名书和单书刷新开关，`tests/android_shelf_intro.py` 验证三种本地格式的简介及离线重启。
- `tests/android_shelf_view_replay.py` 使用五端联测参数，核对云端阅读状态、同名书的独立标注及按需获取简介。
- `tests/android_serial_partial.py` 验证能解析的残缺目录与正文、重复范围头、显式请求单段和完整响应重试。
- `tests/android_serial_updates_ui.py` 检查目录插章、书签和笔记、图文段落位置、断网重开和失败后的更新提醒。
- `tests/android_refresh_login.py` 在 LegadoLab 用虚构站点验证同源多书刷新、分站登录、取消、重复拒绝、跳过设置、阅读位置与新章续传。开启「不保留活动」后同时检查页面销毁事件。
- `tests/android_serial_shelf_ui.py` 在两个临时书源上验证整架刷新、部分失败、折叠分卷和原位选章。
- `tests/android_serial_updates_replay.py` 验证新章任务重选、旧任务断点、取消、坏缓存、失败重试和全部读完。
- `tests/android_book_link_ui.py` 验证两个入口、重试、横竖屏、取消与重启后防重复。`tests/android_book_link_edges.py` 检查无效链接、候选回退、过期预览和换源前的版本。
- `tests/android_book_link_replay.py` 使用与下方在线阅读联测相同的五端参数，核对安卓和 Kindle 先后加书时的书源、目录、续读和批注。
- `tests/android_online_ui.py` 操作「发现 → 在线搜书」，覆盖失败重试、选源、翻页、旋转、加入书架、选章与添加书签。
- `tests/android_search_scope.py` 在隔离模拟器中登录虚构书源，核对同名站点的选择、登录筛选、往返管理、停用拦截和关键词的实际接收方。
- `tests/android_login_recreate.py` 在独立的 LegadoLab 中测试登录期间的页面销毁。先在该模拟器的系统开发者选项开启「不保留活动」。测试读取 Android 的页面销毁事件，验证取消、补搜、图书详情和目录请求，以及更换账号、进程退出后不会重放搜索。测试结束后关闭此选项或回收临时模拟器。
- `tests/android_reading_login.py` 沿用上述环境，核对首次开章、翻章以及从详情和阅读菜单发起的离线下载。分别取消和完成登录，按站点请求次数检查有无误翻章、重复下载或重复获取目录。
- `tests/android_open_recovery_ui.py` 验证缺章、筛选与试读、修复目录、限流后回翻和重启。
- `tests/android_open_recovery_dav.py` 用延迟的 503 响应检查失败退出、原位重试和离线重开时的真实段落位置。
- `tests/android_open_recovery_conflicts.py` 验证选择未下载的进度、改版后查看章首，以及切到后台后另一端的新进度不会被覆盖。
- `tests/android_online_edges.py` 验证 POST、GB18030、分页循环、目录重排、中断重试与离线缓存。
- `tests/android_online_replay.py` 使用 `--ports` 依次指定 PW2、KPW3、KV、PW6 四个模拟器的 SSH 端口，用 `--key` 指定测试密钥，`--soft` 和 `--hard` 分别指定软浮点和硬浮点版 Kindle 工作进程。核对从两端加入的同名书、进度锚点、书签、笔记以及断网重开。另加 `--serial` 验证目录插章后安卓与四台 Kindle 的续读和批注。

### 离线阅读、封面与导出

封面联测沿用以上环境。`tests/android_covers_replay.py` 接受与在线阅读五端联测相同的参数，覆盖同名 EPUB、跨端换图和恢复。`tests/android_covers_ui.py` 使用 Android 15 的系统文件选择器和测试图片验证预览、取消、保存及恢复。`tests/android_covers_faults.py` 验证离线保存、切换账号、传输中断、延迟回执和损坏数据。

`tests/android_downloads_replay.py` 检查排队、同章请求复用、故障恢复与目录重排。`tests/android_downloads_isolation.py` 检查切换账号、拒绝访问、连续失败及远端移出。`tests/android_downloads_ui.py` 验证下载范围、按钮和断网重读。

`tests/android_offline_check.py` 覆盖连续可读范围、损坏的正文和图片、旧缓存图文核对、选择性补图、切换账号、断线恢复和 16,384 章目录。 `tests/android_offline_ui.py` 在安卓实际界面检查书架入口、目录筛选、按原章号跳转、暂停和恢复、目录文件损坏与强制停止后续读。

离线导出联测用相同的五端参数运行 `tests/android_export_replay.py`，加 `--numbered` 验证带页码的续页。关停样站后，对照 EPUB 和 TXT、安卓重新导入以及四台 Kindle 读取的原文、图片和脚注。另用 `tests/android_export_edges.py` 检查边界、损坏和补图重导，`tests/android_export_large.py` 检查大图书与稀疏长目录，`tests/android_export_ui.py` 通过本机测试模拟器的系统文件选择器保存样书。

图文联测使用相同的五端参数运行 `tests/android_illustrated_replay.py`。默认验证末章的同源「下一页」链接，另加 `--numbered` 验证带页码的地址。加 `--batch` 可在第一次阅读前下载整本并断网重启安卓端，再进行跨设备同步。用例还覆盖旧缓存修复、图后批注、UTF-16 分段边界、图片校验和离线重启。单独运行 `tests/android_illustrated_ui.py` 检查阅读界面，加 `--retry` 复现一次坏图并点按重试，加 `--upgrade` 可验证旧缓存的「补图」入口。

在线封面使用相同的五端参数运行 `tests/android_artwork_replay.py`，检查同名书、原图保护、双向传图和恢复。`tests/android_artwork_edges.py` 使用两个独立回环端口验证跨站请求、图片损坏、超限和停用书源。`tests/android_artwork_ui.py` 检查搜索、详情、断网重启与恢复的实际像素。`tests/android_artwork_scroll.py` 用 80 条结果验证快速滚动。界面测试使用 840 × 1640、345 dpi 的 Android 15 测试机。

### 跨端同步、文档与固定版式

四端联测使用 Android 与 Kindle 联测脚本（`tests/android_webdav_replay.py`）。参数 `--ports` 依次指定本机 PW2、KPW3、KV 模拟器的 SSH 端口，`--key` 是模拟器密钥，`--worker` 为对应 ARM 测试程序。附加 `--ui` 验证安卓冷启动、临时阅读、下载和返回书架。测试会重置一次性模拟器中的 lab 应用数据。所有账号、原件和服务都由测试在本机生成。

三格式联测脚本（`tests/android_formats_replay.py`）沿用以上端口、密钥和程序参数，另需传入 `--mobi-helper` 指向同架构的 Kindle MOBI 转换工具。分别使用 `--origin pw2` 和 `--origin android` 测试两个发书方向。加上 `--ui` 会通过 Pillow 检查插图和脚注的实际显示，并操作目录、下一章和重新开书。异常与大章节测试（`tests/android_formats_edges.py`）仅需隔离安卓模拟器，也会清空该测试应用的数据。

PDF 和 CBZ 测试使用 Kindle 工程的 `tests/android_folio_replay.py`。与文档联测参数相同，需在 `--worker` 旁提供配套的 `kindle-pages`。`tests/android_folio_ui.py` 在 840 × 1640 的隔离模拟器中检查目录、跳页、裁边、适宽、旋转和重新开书。`tests/android_pdf_find.py` 测试离线文字提取和暂停继续。`tests/android_pdf_find_ui.py` 使用文档联测参数，检查高亮、预览与确认后在三台 Kindle 上的续读位置。这些测试会重置实验应用。

文档联测使用 `tests/android_documents_replay.py`，传入 `--ports`、`--key` 和 `--worker`，分别以 `--origin android` 和 `--origin pw2` 验证五种原书的双向续读。`tests/android_documents_edges.py` 用系统文件选择器验证扩展名别名，并检查损坏和超限的原书。两项检查都会清空一次性安卓测试应用的数据。

固定版式联测（`tests/android_layout_replay.py`）需要 Pillow 和 fontTools。使用同一套隔离环境和 `KL_PLUS_LAB=1`，从 Kindle 工程运行，三组测试各用独立的空白测试书架。

- `--projections` 核对 SVG 的渐变、裁剪、链接、跨页方向和字体回退。
- `--ui` 操作屏幕旋转、左右页书签、链接跳转与单页切换。
- `--ports`、`--key`、`--worker` 和 `--pages-helper` 一起使用。最后一项指定与 Kindle 模拟器对应的 `kindle-pages`，验证跨设备进度、书签和笔记。

### 阅读界面与词典

以下测试在同级 Kindle 工程根目录运行，使用前述一次性安卓模拟器，会重置 lab 应用数据。

```sh
export KL_PLUS_LAB=1
python3 -Bu tests/android_reader_paper.py
python3 -Bu tests/android_reader_themes.py
python3 -Bu tests/android_page_zoom.py
python3 -Bu tests/android_svg_replay.py --ui
python3 -Bu tests/android_svg_replay.py --edges
python3 -Bu tests/android_svg_replay.py --wrappers
python3 -Bu tests/android_dav_interruptions.py
python3 -Bu tests/android_words_replay.py
python3 -Bu tests/android_words_limits.py
python3 -Bu tests/android_words_selection.py
python3 -Bu tests/android_words_ui.py
```

词典测试使用生成的词库、样书和本机 WebDAV。运行 `android_words_ui.py --review` 可单独检查窄屏和横屏复习。需要对照 KLD1 索引时，先在同级 Kindle 工程运行 `tests/android_words_kindle.py`，通过 `--ports` 依次指定 PW2、KPW3、KV、PW6 本机端口，通过 `--key`、`--soft` 和 `--hard` 指定模拟器密钥及两种 ABI 的 worker，使用 `--output .build/mobile-reader-words-lab`。再运行 `python3 -Bu tests/android_words_replay.py --compare` 比较五份索引。
