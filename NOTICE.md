# 上游项目与致谢

- **上游项目** [LegadoBox](https://github.com/jun3chou/LegadoBox)
- **原作者** [Hide On Bed（@jun3chou）](https://github.com/jun3chou)
- 感谢 LegadoBox 的所有贡献者。
- **所用版本** [1329457408f465cf47e902b865597560237d4f5d](https://github.com/jun3chou/LegadoBox/tree/1329457408f465cf47e902b865597560237d4f5d/android-app) · [上游许可](https://github.com/jun3chou/LegadoBox/blob/1329457408f465cf47e902b865597560237d4f5d/LICENSE)

## 安卓端的改动

开源阅读plus 安卓版由 [Isword先生](https://github.com/IswordSun) 独立维护，采用 [AGPL-3.0-only](LICENSE)。截至 2026-12-28，基于上游安卓端的改动如下。

| LegadoBox 源文件 | 本项目对应实现 | 改动 |
| --- | --- | --- |
| [TxtReader.java](https://github.com/jun3chou/LegadoBox/blob/1329457408f465cf47e902b865597560237d4f5d/android-app/app/src/main/java/cn/legadobox/companion/reader/TxtReader.java) | [TxtIndex.java](app/src/main/features/layout/org/legado/plus/TxtIndex.java) | 早期 TXT 导入参考了编码判断和分章逻辑，现按 Kindle 端的章节边界和位置规则建立索引。 |
| [LanDiscoveryEngine.java](https://github.com/jun3chou/LegadoBox/blob/1329457408f465cf47e902b865597560237d4f5d/android-app/app/src/main/java/cn/legadobox/companion/net/LanDiscoveryEngine.java) | [BoxDiscovery.java](app/src/main/features/kindle/org/legado/plus/BoxDiscovery.java) | 改写局域网服务发现，仅显示候选设备，不自动连接或保存地址。 |
| [QrScanActivity.java](https://github.com/jun3chou/LegadoBox/blob/1329457408f465cf47e902b865597560237d4f5d/android-app/app/src/main/java/cn/legadobox/companion/QrScanActivity.java) | [BoxScanActivity.java](app/src/main/features/kindle/org/legado/plus/BoxScanActivity.java) | 适配扫码页面、地址校验、权限和返回流程，扫码后先确认设备地址。 |

本项目另行实现了首页与导航、书架、阅读存储、书源助手集成和 WebDAV 同步。安卓端的 [阅读工具](app/src/main/features/kindle/org/legado/plus/BoxReadingActivity.java) 通过 [原版工具箱协议](https://github.com/jun3chou/LegadoBox/tree/1329457408f465cf47e902b865597560237d4f5d/kindle-server) 连接 Kindle。工具箱服务由用户单独运行。未引入 LegadoBox 的 SSH、蓝牙和系统管理功能。

「发现」中的 [站点搜索](app/src/main/features/catalog/org/legado/plus/CatalogActivity.java) 和 [下载导入](app/src/main/features/catalog/org/legado/plus/CatalogDownload.java) 参考了 Hide On Bed 的 LegadoBox [Z-Library](https://github.com/jun3chou/LegadoBox/blob/1329457408f465cf47e902b865597560237d4f5d/kindle-server/zlib_client.go) 和 [Kmoe](https://github.com/jun3chou/LegadoBox/blob/1329457408f465cf47e902b865597560237d4f5d/kindle-server/kmoe_client.go) 的功能和分卷流程。安卓端通过独立 WebView 访问用户指定的网站，使用本机阅读器导入文件，不依赖上游 Go 服务。

## 其他组件

- 手机书源登录使用 [AndroidX WebKit 1.12.1](https://developer.android.com/jetpack/androidx/releases/webkit#1.12.1) 管理独立的 WebView 配置，采用 [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0)。

- [Legado plus for Kindle](https://github.com/IswordSun/Legado-plus-for-Kindle) 的阅读解析、渲染源码和构建补丁保存在 [parser/shared](parser/shared/)。安卓构建使用此目录的快照，包含本次跨端开发中的变更。
- [在线书源解析器](parser/src/online/) 中的 HTML、JSONPath、正则及规则拆分代码沿用 Kindle 版对 [Legado Tauri reader-core](https://github.com/FanhuaAwA/legado/tree/d9f1890a160055bb95739a13a010e800966aeadd/crates/reader-core) 的适配。原作者为 Legado Tauri Contributors，保留 [MIT 许可与版权声明](parser/shared/engine/rules/LICENSE-MIT.txt)。两端共用[选择器、列表规则、登录表单、脚本变量、旧脚本处理和请求模板](parser/shared/engine/rules/)。安卓端另接入分阶段解析、进程通信、设备内的登录和缓存存储及资源限制。
- 书源脚本用到的简繁转换沿用 Kindle 版的 [Quick Chinese Transfer 词典及阅读排除词](parser/shared/engine/data/README.md)，附带上游说明、Apache 2.0 和 GPL 3.0 许可文本。
- 安卓端通过 [rquickjs 0.7.0](https://github.com/DelSkayn/rquickjs) 运行本地解析脚本。原始版权声明与许可见 [rquickjs](parser/NOTICE-rquickjs.txt) 和 [QuickJS](parser/NOTICE-QuickJS.txt)。
- MOBI 与 AZW3 转换使用 [libmobi 0.12](https://github.com/bfabiszewski/libmobi/tree/v0.12)，固定版式使用 [MuPDF](https://mupdf.com/)。构建脚本会下载并校验相应源码。
- SVG 绘制使用 [resvg](https://github.com/linebender/resvg)，位图解码使用 [stb_image](parser/shared/native/core/vendor/stb_image.h)。Rust 依赖版本见 [解析器锁文件](parser/Cargo.lock) 和 [矢量渲染锁文件](parser/shared/engine/vector/Cargo.lock)。
- 二维码解码使用 [ZXing Core 3.5.3](https://github.com/zxing/zxing/tree/zxing-3.5.3)，采用 [Apache-2.0](https://github.com/zxing/zxing/blob/zxing-3.5.3/LICENSE)。

- [内置词典](app/src/main/assets/lexicon/cedict-NOTICE.txt) 取自 MDBG 发布的 CC-CEDICT（2026-12-04），按简体词头整理为压缩 TSV，词典数据沿用 CC BY-SA 4.0。繁简字表取自 [OpenCC 1.1.9](https://github.com/BYVoid/OpenCC/blob/ver.1.1.9/data/dictionary/TSCharacters.txt)，保留每字首个候选，见 [Apache-2.0 许可](app/src/main/assets/lexicon/opencc-LICENSE.txt)。

各第三方组件保留原作者的版权声明及各自的许可条款。

## 正文字体

[霞鹜文楷 Regular 1.522](https://github.com/lxgw/LxgwWenKai/tree/061398910b550e1c68a302b4641aaf0e20bbf3ae) 由 LXGW 基于 Klee One 制作。随应用提供未修改的 TTF，保留[版权声明及 SIL Open Font License 1.1 全文](app/src/main/assets/fonts/LXGW-WenKai-OFL.txt)。

[思源黑体 Source Han Sans SC Normal 2.002](https://github.com/adobe-fonts/source-han-sans/releases/tag/2.002R) 由 Adobe 发布，随应用提供未修改的 OTF，用于与同款网页字形配套排版。见[版权声明及 SIL Open Font License 1.1 全文](app/src/main/assets/fonts/SourceHanSans-OFL.txt)。

## 扩展区汉字

Legado Rare Han 是 GlyphWiki Project 的 HanaMinB 字体子集，按 Hanazono Font License 使用。见[字体来源与许可](app/src/main/assets/fonts/LegadoRareHan-NOTICE.txt)。两端共用 Kindle 工程的 `scripts/subset-rare-han.py` 生成的字库。
