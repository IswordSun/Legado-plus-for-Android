# 使用与开发说明

## 和 Kindle 共用书架

1. 在「我的 → WebDAV」填写与 Kindle 相同的服务器地址、账号和应用密码。使用服务根地址，如 `https://dav.example.org/dav/`。公网只支持 HTTPS。局域网使用 HTTP 会明文传输账号和数据。
2. 「测试连接」只检查目录访问。「连接并同步」保存设置并合并数据。启用自动同步和书架同步后，支持的本地原书会随书架上传。内置试读、网页登录信息和 WebDAV 密码不参与同步。
3. 启动或返回书架时自动合并，开书获取进度和批注。云端书按需下载到临时目录，点阅读页顶部的下载图标可离线保留。离开阅读页时保存进度并尝试回传。系统结束进程或断网后，待同步的修改保留到下次同步。
4. 多台设备离线改了同一本书的进度时，可在 WebDAV 页面选择要保留的位置。移出书架操作会同步，云端原件保留。重新导入相同文件可恢复。

WebDAV 连接意外中断时，元数据读取最多重试一次。上传原书或写入定位记录时若应答丢失，会先核对服务端内容，避免重复上传或覆盖冲突数据。

TXT 和可重排 EPUB、MOBI、AZW3 支持双向续读、书签、划线和笔记。两端按原文件字节摘要认书，同名文件可能是不同版本。其他格式和在线书源暂时只显示云端书架条目。旧版手机书架若未保留原件，需要重新导入同一 TXT。

书源助手的内部页面不对外开放，WebView 在独立进程运行。手机登录仅代表手机会话。只有书源提供设备授权并经用户确认，Kindle 才能独立访问相应内容。手机端不会导出网页 Cookie。

## 构建和本地验证

阅读组件默认使用 `parser/shared` 中的源码。跨端联调时，可将 `KINDLE_ROOT` 设置为兼容的 Kindle 工程绝对路径。需要 Zig、Rust 和目标标准库（默认 `rustup target add aarch64-unknown-linux-musl`）。目标默认为 arm64-v8a，SDK 脚本可用 `PLUS_ABI` 选择其他目标，Gradle 可用 `-PplusAbi`。首次编译会检查 libmobi 0.12 源包，缺失时从上游下载并核对 SHA-256。解析器依赖由 `parser/Cargo.lock` 固定。安卓和 Kindle 共用 `parser/shared/engine/vector` 的 SVG 绘制与字体解析代码，其渲染依赖由该目录的 `Cargo.lock` 固定。

MOBI 和 AZW3 使用和 Kindle 端相同的 libmobi 补丁转换。EPUB 共用 Kindle 的章节拆分、目录、正文、脚注和样式解析代码。只支持无加密原书。

- 固定页按照出版社的跨页声明和阅读方向排列。点底部页码选择单页或自动跨页，双击某一侧可单独查看该页。双页模式下，添加书签时可选左页或右页。
- 固定页使用 Kindle 的 MuPDF 1.28.7 渲染组件。首次构建时会核验源码归档，缺失时从上游下载。固定页中的独立 SVG、XHTML 内嵌和引用的 SVG，以及重排正文引用的 SVG，使用 resvg 渲染文字、渐变、裁剪和图形复用。支持书内字体和相对路径引用的 PNG、JPEG。缺图时保留其余内容。不会执行书内脚本、联网下载图片或读取书外文件。
- 重排正文保留读者的字体设置，局部样式可使用书内 TTF、OTF。缺失或损坏时使用备用字体。安卓使用系统文字布局，分页随屏幕和字号变化，跨设备同步使用原书位置。

开发环境使用 SDK 35、最低 API 26、Java 17 和 Android Gradle Plugin 8.13.2。仓库未内置 Gradle Wrapper。也可在仓库根目录通过 SDK 工具链检查 Java、资源、清单和字节码，并运行配对相关测试。

```sh
bash assistant/check.sh --plus
```

## 跨设备联测

本节使用维护者工作区内额外的 Kindle 测试脚本，独立构建无需这些脚本。

本机离线联测使用独立的 `org.legado.plus.lab`。只在隔离的 LegadoLab 一次性模拟器上运行，保持飞行模式和回环转发。实验入口及本机证书不进入正式源集。以下操作针对全新测试数据，详见助手联测说明（`tests/browser-login.md`）。

```sh
bash assistant/check.sh --plus-lab
adb -s emulator-5576 install -r -t .build/android-plus/lab/loopback.apk
python3 -B ../Kindle-Legado/tests/android_plus_ui.py
```

四端联测使用 Android 与 Kindle 联测脚本（`tests/android_webdav_replay.py`）。参数 `--ports` 依次指定本机 PW2、KPW3、KV 模拟器的 SSH 端口，`--key` 是模拟器密钥，`--worker` 为对应 ARM 测试程序。附加 `--ui` 验证安卓冷启动、临时阅读、下载和返回书架。测试会重置一次性模拟器中的 lab 应用数据。所有账号、原件和服务都由测试在本机生成。

三格式联测脚本（`tests/android_formats_replay.py`）沿用以上端口、密钥和程序参数，另需传入 `--mobi-helper` 指向同架构的 Kindle MOBI 转换工具。分别使用 `--origin pw2` 和 `--origin android` 测试两个发书方向。加上 `--ui` 会通过 Pillow 检查插图和脚注的实际显示，并操作目录、下一章和重新开书。异常与大章节测试（`tests/android_formats_edges.py`）仅需隔离安卓模拟器，也会清空该测试应用的数据。

固定版式联测（`tests/android_layout_replay.py`）需要 Pillow 和 fontTools。使用同一套隔离环境和 `KL_PLUS_LAB=1`，从 Kindle 工程运行，三组测试各用独立的空白测试书架。

- `--projections` 核对 SVG 的渐变、裁剪、链接、跨页方向和字体回退。
- `--ui` 操作屏幕旋转、左右页书签、链接跳转与单页切换。
- `--ports`、`--key`、`--worker` 和 `--pages-helper` 一起使用。最后一项指定与 Kindle 模拟器对应的 `kindle-pages`，验证跨设备进度、书签和笔记。

以下测试在同级 Kindle 工程根目录运行，使用前述一次性安卓模拟器，会重置 lab 应用数据。

```sh
cd ../Kindle-Legado
export KL_PLUS_LAB=1
python3 -Bu tests/android_svg_replay.py --ui
python3 -Bu tests/android_svg_replay.py --edges
python3 -Bu tests/android_svg_replay.py --wrappers
python3 -Bu tests/android_dav_interruptions.py
```

## 图标资源

[图标源文件和 6 种 PNG 尺寸](artwork/)用于展示。应用内的图标和系统桌面图标共用 `assistant/src/main/res/drawable/plus_book.xml`。桌面使用自适应图层，Android 13 及以上同时提供单色层，圆形或方形外轮廓由启动器决定。
