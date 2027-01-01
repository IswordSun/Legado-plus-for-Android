# 安卓主应用

[项目首页](../README.md) · [文档目录](../docs/README.md) · [构建与发布](../docs/development/README.md) · [测试说明](../docs/development/testing.md)

从 [Entry.java](src/main/java/org/legado/plus/Entry.java) 和 [HomeActivity.java](src/main/java/org/legado/plus/HomeActivity.java) 进入应用。[基础代码](src/main/java/org/legado/plus/) 还包括应用初始化、页面、图标和通用工具。

## 按功能找代码

| 目录 | 负责的功能 | 常用入口 |
| --- | --- | --- |
| [`shelf`](src/main/features/shelf/org/legado/plus/) | 书架、分组、详情与封面 | [ShelfView](src/main/features/shelf/org/legado/plus/ShelfView.java)、[BookDetailsPanel](src/main/features/shelf/org/legado/plus/BookDetailsPanel.java) |
| [`reader`](src/main/features/reader/org/legado/plus/) | 阅读页、菜单、目录、划线和笔记 | [BookActivity](src/main/features/reader/org/legado/plus/BookActivity.java)、[ReaderMenu](src/main/features/reader/org/legado/plus/ReaderMenu.java) |
| [`layout`](src/main/features/layout/org/legado/plus/) | 分页、字体、图文排版与竖排 | [RichPage](src/main/features/layout/org/legado/plus/RichPage.java)、[VerticalText](src/main/features/layout/org/legado/plus/VerticalText.java) |
| [`sources`](src/main/features/sources/org/legado/plus/) | 书源管理、登录授权与脚本 | [SourceManager](src/main/features/sources/org/legado/plus/SourceManager.java)、[SourceLoginActivity](src/main/features/sources/org/legado/plus/SourceLoginActivity.java) |
| [`online`](src/main/features/online/org/legado/plus/) | 搜书、换源、追更与离线缓存 | [OnlineSearch](src/main/features/online/org/legado/plus/OnlineSearch.java)、[OfflineQueue](src/main/features/online/org/legado/plus/OfflineQueue.java) |
| [`catalog`](src/main/features/catalog/org/legado/plus/) | 「发现」中的图书与漫画检索、下载 | [CatalogActivity](src/main/features/catalog/org/legado/plus/CatalogActivity.java)、[CatalogDownload](src/main/features/catalog/org/legado/plus/CatalogDownload.java) |
| [`sync`](src/main/features/sync/org/legado/plus/) | WebDAV、书架、阅读进度与云端资源 | [Sync](src/main/features/sync/org/legado/plus/Sync.java)、[DavLayout](src/main/features/sync/org/legado/plus/DavLayout.java) |
| [`kindle`](src/main/features/kindle/org/legado/plus/) | 旧版 Kindle 设备管理（当前无界面入口） | [BoxHub](src/main/features/kindle/org/legado/plus/BoxHub.java)、[BoxBookTransfer](src/main/features/kindle/org/legado/plus/BoxBookTransfer.java) |
| [`wifi`](src/main/features/wifi/org/legado/plus/) | Wi-Fi 传书与文件导入 | [WifiTransferActivity](src/main/features/wifi/org/legado/plus/WifiTransferActivity.java)、[WifiImports](src/main/features/wifi/org/legado/plus/WifiImports.java) |
| [`dictionary`](src/main/features/dictionary/org/legado/plus/) | 离线词典与生词本 | [Lexicon](src/main/features/dictionary/org/legado/plus/Lexicon.java)、[WordsActivity](src/main/features/dictionary/org/legado/plus/WordsActivity.java) |
| [`stats`](src/main/features/stats/org/legado/plus/) | 阅读计时与统计 | [ReadingClock](src/main/features/stats/org/legado/plus/ReadingClock.java)、[ReadingDashboard](src/main/features/stats/org/legado/plus/ReadingDashboard.java) |
| [`settings`](src/main/features/settings/org/legado/plus/) | 应用外观、开发者信息与在线升级 | [AppAppearance](src/main/features/settings/org/legado/plus/AppAppearance.java)、[UpdateActivity](src/main/features/settings/org/legado/plus/UpdateActivity.java) |

## 新增和测试代码

- 每个功能目录都是独立的 Java 源码根目录，仍属 `:app` 模块。新增类放在 `src/main/features/<功能>/org/legado/plus/`，沿用 `package org.legado.plus;`，保留包内可见性。[Gradle](build.gradle.kts) 和 [SDK 脚本](../scripts/check.sh) 自动读取这些目录。
- 应用清单在 [AndroidManifest.xml](src/main/AndroidManifest.xml)，界面资源和随应用分发的文件分别在 [res](src/main/res/) 和 [assets](src/main/assets/)。
- [主机测试](src/test/java/org/legado/plus/) 与 [模拟器联测代码](src/lab/java/org/legado/plus/) 分开存放。仅 SDK 的 `--plus-lab` 模式加载联测入口及测试用例。正式构建使用 `src/main`。
- 配对和网页授权见 [assistant](../assistant/README.md)。底层解析与两端共享的规则见 [parser](../parser/) 和[同步说明](../docs/development/source-engine.md)。
