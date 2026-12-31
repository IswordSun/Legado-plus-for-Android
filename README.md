# <img src="docs/artwork/icon-96.png" width="34" align="absmiddle" alt=""> 开源阅读plus

**Legado plus for Android** · 在手机上读本地书、搜书和下载连载，也能与 [Kindle](https://github.com/IswordSun/Legado-plus-for-Kindle) 同步书架和进度。

**[下载 v0.1.5 APK](https://github.com/IswordSun/Legado-plus-for-Android/releases/download/v0.1.5/Legado-plus-for-Android-v0.1.5-arm64-v8a.apk)** · Android 8+ ARM64 · [更新说明](docs/releases/0.1.5.md)

基于 [LegadoBox](https://github.com/jun3chou/LegadoBox) 开发，由 [Isword先生](https://github.com/IswordSun) 独立维护。感谢原作者 **[Hide On Bed（@jun3chou）](https://github.com/jun3chou)** 和上游贡献者。[来源与修改说明](NOTICE.md)

> **WebDAV 升级提醒**　先在旧版同步并备份，再升级所有设备。Kindle v0.7.6 和安卓 v0.1.5 起使用新目录。[迁移步骤](#跨设备续读)

| 书架分组 | 中文排版 | 主题配色 |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/shelf.png" width="268" alt="书架上的置顶分组、书籍封面和继续阅读入口">](docs/screenshots/shelf.png) | [<img src="docs/screenshots/reader.png" width="268" alt="横排正文两端对齐，保留段首缩进和段末短行">](docs/screenshots/reader.png) | [<img src="docs/screenshots/appearance.png" width="268" alt="在外观中预览森系、海盐、琥珀和紫藤四种配色">](docs/screenshots/appearance.png) |

<details>
<summary>更多截图 · 插图与脚注、离线查词、阅读笔记</summary>

| 图文阅读 | 离线查词 | 阅读笔记 |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/illustrated.png" width="268" alt="带插图和脚注的章节">](docs/screenshots/illustrated.png) | [<img src="docs/screenshots/dictionary.png" width="268" alt="在正文中查询单词并加入生词本">](docs/screenshots/dictionary.png) | [<img src="docs/screenshots/notes.png" width="268" alt="搜索书签、划线和笔记，按类型筛选并导出">](docs/screenshots/notes.png) |

</details>

安卓模拟器截图，使用演示数据。部分界面为早期版本，点图可放大。

## 在手机上读书

- **安装与更新**　支持 Android 8.0 及以上的 ARM64 设备。下载 APK 后在手机上打开安装。已有旧版可在「我的 → [在线升级](docs/releases/README.md#安卓在线升级)」更新，或直接覆盖安装。若提示签名不一致，请保留原应用。
- **导入本地书**　点「书架 → ＋ → 导入本地书」，选择无 DRM 的 TXT、EPUB、MOBI、AZW3、PDF 或 CBZ 等文件。也可点「书架 → ＋ → [Wi-Fi 传书](docs/guides/library.md#wi-fi-传书)」，从同一局域网的浏览器发送书籍、字体、词典和书源。
- **搜书与追更**　在「发现 → 书源管理」导入可信书源，按需[在手机上登录](docs/guides/online.md#在手机上登录书源)，再到「发现 → 在线搜书」阅读或[下载新章](docs/guides/online.md#追更与下载新章)。无需 Kindle 或 WebDAV，手机的网页登录状态仅保存在本机。
- **排版与翻页**　点正文中央呼出菜单，在「排版」中调整[字体与间距](docs/guides/reading.md#阅读主题)，在「设备」中切换[翻页和滚动](docs/guides/reading.md#翻页与菜单)。横排中文自动两端对齐，段末短行保持自然长度。应用配色在「我的 → 外观」中切换。
- **查词和摘录**　长按正文可查词、划线、写笔记。到「我的 → 词典与生词本」[复习生词](docs/guides/reading.md#离线词典与生词本)，或在[阅读笔记](docs/guides/reading.md#阅读笔记)里筛选摘录，导出 Markdown 或 TXT。

## 跨设备续读

两端使用同一个 WebDAV 地址和账号，无需配对。[旧版迁移](docs/releases/0.1.5.md#跨设备同步)时保留原地址和旧目录，应用会自动创建 `LegadoPlus/`，只迁移已开启的项目。迁移后请停用旧版，避免新记录留在旧目录。

1. 在「我的 → WebDAV」填写账号信息，选择同步内容。Kindle 端在「设置 → 云端同步 → 同步内容」选择对应项目。
2. 如需同步分组和置顶，手机开启「书架分组和置顶」，Kindle 开启「分组与书源」。
3. 手机首次连接时点「连接并同步」。先同步有阅读记录的设备，再到另一台同步并核对书架、进度、书签和笔记。

开启自动同步和书架同步后，支持的本地原书也会上传。自备字体和离线词典默认关闭，可分别开启并[按需下载](docs/guides/sync.md#字体与词典按需同步)。

**局域网直连（可选）**　在 Kindle 上运行 LegadoBox，两端连入同一可信 Wi-Fi，从手机底部「Kindle」页[连接设备](docs/guides/kindle.md#从-kindle-接着读)，就能传书、遥控翻页或[整理 Kindle 摘录](docs/guides/kindle.md#从-kindle-整理笔记)。

## 文档与许可

[使用指南](docs/README.md) · [图书与漫画](docs/guides/discovery.md#从发现页下载图书与漫画) · [离线导出](docs/guides/online.md#把缓存的连载导出为-epub-或-txt) · [书源助手](docs/guides/kindle.md#用手机登录-kindle-书源开发版) · [跨端同步](docs/guides/sync.md#和-kindle-共用书架)

[项目结构](app/README.md) · [构建与测试](docs/development/README.md#构建和本地验证) · [历史版本](https://github.com/IswordSun/Legado-plus-for-Android/releases) · [AGPL-3.0-only](LICENSE) · [上游项目与致谢](NOTICE.md)
