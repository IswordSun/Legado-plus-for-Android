# 安卓构建与发布

[文档目录](../README.md) · [项目首页](../../README.md)

## 构建和本地验证

在安卓仓库根目录运行以下命令。安装 JDK 21、Android SDK 35 和 Build Tools 35.0.0，设置 `JAVA_HOME` 和 `ANDROID_HOME`。SDK 检查脚本还使用 Bash、Python 3、OpenSSL、curl、zip 和 unzip。

阅读组件默认使用 `parser/shared` 中的源码。跨端联调时，可将 `KINDLE_ROOT` 设置为兼容的 Kindle 工程绝对路径。需要 Zig、Rust 和目标标准库（默认 `rustup target add aarch64-unknown-linux-musl`）。目标默认为 arm64-v8a，SDK 脚本可用 `PLUS_ABI` 选择其他目标，Gradle 可用 `-PplusAbi`。首次编译会检查 libmobi 0.12 和 MuPDF 1.28.7 源码包，缺失时从上游下载。默认缓存目录为 `.build/parser/`，构建脚本会核对两个包的 SHA-256。解析器依赖由 `parser/Cargo.lock` 固定。安卓和 Kindle 共用 `parser/shared/engine/vector` 的 SVG 绘制与字体解析代码，其渲染依赖由该目录的 `Cargo.lock` 固定。

开发环境使用 SDK 35、最低 API 26、Java 17 和 Android Gradle Plugin 8.13.2。仓库未内置 Gradle Wrapper。也可在仓库根目录通过 SDK 工具链检查 Java、资源、清单和字节码，并运行配对相关测试。

```sh
bash scripts/check.sh --plus
```

`--plus` 检查主应用，不签名也不安装。只检查独立书源助手时运行 `bash scripts/check.sh`。原有的 `assistant/check.sh` 会把参数原样传给新脚本。

也可用 Android Studio 打开仓库根目录。命令行使用 Gradle 8.14.3 时可运行以下编译检查。

```sh
gradle :app:compileDebugJavaWithJavac :app:compileReleaseJavaWithJavac \
  :app:compileDebugUnitTestJavaWithJavac :assistant:compileDebugUnitTestJavaWithJavac
```

主应用的 [Java 源码按功能分目录](../../app/README.md)。[构建脚本](../../scripts/check.sh) 直接运行带 `main` 方法的主机测试，Gradle 的测试编译任务只负责编译。安卓与 Kindle 的脚本核对方法见[共享代码](source-engine.md)，模拟器验证见[联测说明](testing.md)。

## 生成可覆盖安装的 APK

在 `app/build.gradle.kts` 递增 `versionCode` 和三段式 `versionName`。准备一个保存在仓库外的长期签名密钥及其口令文件，安全备份两者。SDK 构建脚本使用绝对路径，默认密钥别名为 `legado-plus`，可通过 `PLUS_KEY_ALIAS` 指定。口令文件的第一行是密钥库和私钥共用的口令。

```sh
export PLUS_KEYSTORE="$HOME/.android/legado-plus/signing.p12"
export PLUS_PASSWORD_FILE="$HOME/.android/legado-plus/signing.pass"
export PLUS_RELEASE_NOTES="本次更新说明"
bash scripts/check.sh --plus-phone
```

产物在 `.build/android-plus/phone/`，默认适配 `arm64-v8a`。构建不会自动发布。发布时在安卓仓库创建 `v版本号` 正式 Release，将同次构建的 `Legado-plus-for-Android-v版本号-架构.apk` 和 `update-架构.json` 原样作为附件上传，可附上 `.apk.sha256`。请先上传全部附件再发布，且不要替换已发布的包。直连使用 GitHub 返回的附件摘要，加速线路使用 JSON 中的摘要。

## 图标资源

[图标源文件和 6 种 PNG 尺寸](../artwork/)用于展示。应用内的图标和系统桌面图标共用 `assistant/src/main/res/drawable/plus_book.xml`。桌面使用自适应图层，Android 13 及以上同时提供单色层，圆形或方形外轮廓由启动器决定。
