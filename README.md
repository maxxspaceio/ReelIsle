# 映屿 ReelIsle

Windows Eagle 式本地图片 / 视频管理器：不复制原文件，索引多个本地文件夹，
支持标签 / 评分 / 收藏 / 颜色标记 / 智能文件夹 / 查重 / 批量整理，
并通过局域网让手机扫码看图、播视频、改标签、收藏与（经授权）删除。
电脑是唯一数据源。产品规格见上级目录的《映屿-ReelIsle-产品与技术规格.md》。

Clean-room 原创实现：只参考 Piko 的交互模式与技术选型，不含 Piko / PicNest 代码。

## 技术栈

Kotlin 2.5 · Compose Multiplatform Desktop 1.13 · Material 3（主色 `#0E7C86`）·
MediaMP 0.6 / libmpv · Coil 3.7 · AndroidX SQLite bundled 2.7.1（WAL / FTS5）·
Ktor Server 3.6.2（Netty + SSE）· 手机 PWA · Gradle 9.3.1 / jpackage

依赖版本锁定在 `gradle/libs.versions.toml`。MediaMP 与 Compose 版本成对升级。

## 构建与运行

需要 JDK 21。视频封面帧、元数据与转码调用系统 `ffmpeg` / `ffprobe`
（Windows 发行包应捆绑精简构建，见已知限制）。

```powershell
.\gradlew.bat build        # 编译 + 测试
.\gradlew.bat run          # 运行桌面应用
```

命令行参数（开发 / 验证用）：

- `--data-dir=<路径>`：数据库与缓存目录（默认应用数据目录）
- `--add-root=<文件夹>`：启动时添加根目录并扫描
- `--seed-demo`：与 `--add-root` 配合时自动完成首扫

## Windows 打包

jpackage 只能在宿主系统打包，Windows MSI / EXE 必须在 Windows 上构建：

```powershell
.\gradlew.bat packageMsi packageExe
```

或使用仓库内 GitHub Actions workflow（`.github/workflows/windows-package.yml`，
windows-latest）。产物在 `build/compose/binaries/main/`。

## 数据与安全

- 原文件不复制、不静默改写；标签等元数据存本地 SQLite。
- 删除进系统回收站、可撤销、有操作记录；手机删除权限按设备单独开启，默认关闭。
- 局域网服务仅监听内网，未配对设备无法访问素材接口；设备令牌只存哈希。
- 元数据可导出 JSON 并在新库按路径导入恢复。

## 已知限制

- Windows 安装包、真实 Windows 回收站、中文输入法、mpv 硬解矩阵需在 Windows 实机验证。
- HEIC / RAW 预览依赖 ffmpeg 解码能力，随捆绑构建而定。
- 局域网为 HTTP（PWA 安装与 Service Worker 在 iOS 上的限制待真机实测后决定是否上自签 HTTPS）。
- AI 自动分类 / 人脸识别为 V2，未实现。
- 画中画为应用内小窗（主窗口内右下角），不是系统级置顶 PiP；最小化主窗口后小窗不可见。
- 关闭窗口默认最小化到系统托盘、局域网服务继续运行，可在设置中关闭；托盘行为需 Windows 实机验证，无托盘的平台上关闭即退出。
- 拖放归类只改索引（打标签/收藏/评分/颜色），不移动真实文件；移动/删除动真实文件，删除进回收站可撤销。

## Git 约定

按功能点提交，一笔 commit 一个功能，message 写清改动与验证结果，便于排查追踪。
