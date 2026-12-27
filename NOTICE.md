# 上游项目与致谢

- **上游项目** [LegadoBox](https://github.com/jun3chou/LegadoBox)
- **原作者** [@jun3chou](https://github.com/jun3chou) 及 LegadoBox 项目贡献者
- **所用版本** [1329457408f465cf47e902b865597560237d4f5d](https://github.com/jun3chou/LegadoBox/tree/1329457408f465cf47e902b865597560237d4f5d/android-app) · [上游许可](https://github.com/jun3chou/LegadoBox/blob/1329457408f465cf47e902b865597560237d4f5d/LICENSE)

## 安卓端的改动

开源阅读plus 安卓版由 [Isword先生](https://github.com/IswordSun) 独立维护，采用 [AGPL-3.0-only](LICENSE)。截至 2026-12-28，基于上游安卓端的改动如下。

| LegadoBox 源文件 | 本项目对应实现 | 改动 |
| --- | --- | --- |
| [TxtReader.java](https://github.com/jun3chou/LegadoBox/blob/1329457408f465cf47e902b865597560237d4f5d/android-app/app/src/main/java/cn/legadobox/companion/reader/TxtReader.java) | [TxtIndex.java](app/src/main/java/org/legado/plus/TxtIndex.java) | 早期 TXT 导入参考了编码判断和分章逻辑，现按 Kindle 端的章节边界和位置规则建立索引。 |
| [LanDiscoveryEngine.java](https://github.com/jun3chou/LegadoBox/blob/1329457408f465cf47e902b865597560237d4f5d/android-app/app/src/main/java/cn/legadobox/companion/net/LanDiscoveryEngine.java) | [BoxDiscovery.java](app/src/main/java/org/legado/plus/BoxDiscovery.java) | 改写局域网服务发现，仅显示候选设备，不自动连接或保存地址。 |

本项目另行实现了首页与导航、书架、阅读存储、书源助手集成和 WebDAV 同步。未引入 LegadoBox 的 SSH、蓝牙和系统管理功能。

## 其他组件

- [Legado plus for Kindle](https://github.com/IswordSun/Legado-plus-for-Kindle) 的阅读解析、渲染源码和构建补丁保存在 [parser/shared](parser/shared/)。安卓构建使用此目录的快照，包含本次跨端开发中的变更。
- MOBI 与 AZW3 转换使用 [libmobi 0.12](https://github.com/bfabiszewski/libmobi/tree/v0.12)，固定版式使用 [MuPDF](https://mupdf.com/)。构建脚本会下载并校验相应源码。
- SVG 绘制使用 [resvg](https://github.com/linebender/resvg)，位图解码使用 [stb_image](parser/shared/native/core/vendor/stb_image.h)。Rust 依赖版本见 [解析器锁文件](parser/Cargo.lock) 和 [矢量渲染锁文件](parser/shared/engine/vector/Cargo.lock)。
- 二维码解码使用 [ZXing Core 3.5.3](https://github.com/zxing/zxing/tree/zxing-3.5.3)，采用 [Apache-2.0](https://github.com/zxing/zxing/blob/zxing-3.5.3/LICENSE)。

各第三方组件保留原作者的版权声明及各自的许可条款。
