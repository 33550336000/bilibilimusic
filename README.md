#自述

一个基于 Kotlin 编写的 Android 音乐与视频播放器，以 B 站音乐分区、站内搜索与本地音乐库为主要内容来源，支持歌单管理、歌词/弹幕/字幕、自定义外观与液态玻璃效果。

- 包名：`com.tilixibiesi`
- 最低支持：Android 5.0（API 21），targetSdk / compileSdk 37
- 默认存储根：`/sdcard/.Path/system/axeron/long/Android`（可在运行期通过 ADB 命令切换，例如切到应用私有目录 `/data/data/com.tilixibiesi`）
- 构建工具：JDK 26、Gradle 9.9.4、AGP 9.5.3、Kotlin 2.5.0
- 无 AndroidX 依赖：界面、通知、媒体会话、文件提供器等均为自行实现

## 主要功能

- **在线音乐（B 站源）**：音乐分区、关键词搜索、B 站账号登录与凭证状态检测、游客 Cookie 兜底、音质选择（64K / 132K / 192K）、CDN 路由与限流退避
- **视频播放**：画质/音频流选择、弹幕、字幕、进度保存、后台播放
- **本地音乐与歌单**：本地文件扫描、歌单与子歌单、歌曲重命名/恢复原名、屏蔽词、播放统计与歌单足迹、定时停止、播放模式（顺序/随机/单曲循环）、音频焦点模式
- **播放服务**：音乐与视频前台服务、媒体通知与控制、自动缓存与下载、应用内更新检查
- **外观与个性化**：自定义字体颜色/字号、横竖屏背景与亮度、弹窗样式、液态玻璃控制栏与卡片（AGSL 实现）、玻璃刷新率、底部导航栏、语言资源切换、设置导入/导出与恢复默认

## 存储根与 ADB 切换

默认存储根是 `/sdcard/.Path/system/axeron/long/Android`。运行期可用 ADB 命令整体切换（先迁移数据再生效，重启后保持）：

```bash
# 冷启动或运行中均可；切到应用私有目录（无需存储权限）
adb shell am start -n com.tilixibiesi/com.tilixibiesi.ui.MainPagerActivity \
  --es storage_root /data/data/com.tilixibiesi

# 切回默认外部根
adb shell am start -n com.tilixibiesi/com.tilixibiesi.ui.MainPagerActivity \
  --es storage_root /sdcard/.Path/system/axeron/long/Android
```

默认外部根在 API 21/22 靠安装时读写权限、API 23-28 运行时申请 READ/WRITE_EXTERNAL_STORAGE、API 30+ 引导「所有文件访问权限」；切到应用私有目录后不再需要存储权限。

## 获取安装包

正式包与预发布包都发布在 GitHub Releases，通过文件名前缀区分：

| 前缀 | 来源 | 说明 |
|---|---|---|
| `app_Releases-<versionName>.apk` | `main` 分支 / `V*` 标签 | 正式版，保留最近 30 个 |
| `app_Pre-release-<versionName>.apk` | `test` 分支 / 其他分支手动触发 | 预发布版，保留最近 32 个 |

`versionName` 为构建时间戳（`yyyyMMdd-HHmmss`，Asia/Shanghai），从 APK 内读回后用作文件名后缀，保证包名与版本一致。应用内「检查更新」默认只认 `app_Releases-` 前缀，可在设置中开启接受预发布版。

## 分支与 CI

| 分支 | 用途 | 工作流 |
|---|---|---|
| `main` | 正式发布 | `build-release.yml`：lint 门禁 + 单测 + 签名发布正式包 |
| `test` | 预发布 | `build-release.yml`：lint 门禁 + 单测 + 签名发布预发布包 |
| `inspect` | 日常检查（默认落点） | `ci.yml`：lint 门禁 + 单测 + Kotlin 告警检查 + `assembleDebug` 产物，不触碰 Release |

推送 `V*` 标签会自动创建对应标签的 Release 并上传正式包。日常改动建议先推 `inspect` 验证，通过后再合并/推送到 `test` 或 `main`。

### Lint 门禁

`warningsAsErrors = true` 配合已入库的 `app/lint-baseline.xml`，只拦截新增问题、不阻断存量问题。基线不会在普通 CI 中自动生成；需要重建时手动触发 `Lint Baseline Bootstrap` 工作流，或推送包含 `[bootstrap-baseline]` 的提交。

## 本地构建与验证

构建的权威在 GitHub Actions，本地通常无需运行 Gradle。若需本地构建，准备 JDK 26 与 Android SDK（含 `platforms;android-37.0`、`build-tools;37.0.0`），并在 `local.properties` 写入 `sdk.dir`（该文件与 `yuanshen.keystore` 均已被 `.gitignore` 忽略）。

```bash
./gradlew :app:testDebugUnitTest          # 纯 JVM 单元测试
./gradlew :app:lintDebug                  # lint 门禁（基于 baseline）
./gradlew :app:assembleDebug              # debug 包
./gradlew assembleRelease \
  -Psigning.password=<keystore 口令> \
  -Psigning.alias=<key alias> \
  -PversionName=20260101-120000           # 签名 release 包
```

CI 通过 `secrets.KEYSTORE_BASE64`、`secrets.KEYSTORE_PASSWORD`、`secrets.KEY_ALIAS` 恢复签名密钥并校验签名。

## 目录结构

```
app/src/main/kotlin/com/tilixibiesi/
├── bili/         # B 站接口、CDN 路由、登录/Cookie、限流、搜索、歌词/字幕/弹幕、下载
├── data/         # 存储路径、偏好设置、设置项 Schema、歌单与播放统计
├── model/        # 数据模型
├── network/      # HTTP 工具
├── service/      # 音乐/视频前台服务与播放会话、队列、通知、音频焦点
├── ui/           # 页面、Adapter、自定义控件（含液态玻璃）
├── util/         # 缓存、更新检查、通知、权限、文件写入等公共工具
└── debug/        # 调试桥接 ContentProvider
app/src/test/     # 纯 JVM 单元测试
.github/workflows/# CI、发布、lint baseline 工作流
```

## 许可证

本项目采用 [MIT License](LICENSE)。
