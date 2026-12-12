# 映屿 ReelIsle

Windows Eagle 式本地图片 / 视频管理器：不复制原文件，索引多个本地文件夹，
支持标签 / 评分 / 收藏 / 颜色标记 / 智能文件夹 / 查重 / 批量整理，
并通过局域网让手机扫码看图、播视频、改标签/评分/颜色、收藏、上传与（经授权）删除，
还能把素材投到 DLNA 电视。电脑是唯一数据源。产品规格见上级目录的《映屿-ReelIsle-产品与技术规格.md》。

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

## 局域网与手机端

- HTTPS 主入口（47822，自签证书，配对二维码指向它）+ HTTP 兼容入口（47821）：
  证书在本机生成并持久化，SAN 覆盖局域网 IP 与 localhost；私钥只存数据目录。
  手机首次需安装并信任证书（桌面「局域网」页有指纹与 iOS/Android 步骤）；
  旧 HTTP 配对不失效，页面提示一键迁移到 HTTPS 并保留设备与权限。
- 设备管理：已配对设备列表（首次/最近连接）、浏览/删除/上传三权限按设备开关、
  即时生效、单独撤销；删除与上传默认关闭，令牌只存哈希。
- 手机可评分、改颜色、打标签、收藏，与桌面经 SSE 同步；这些只改索引不动原文件。
- 手机上传：2MiB 分片断点续传到可配置导入目录（默认库内 Inbox，自动建根/索引），
  重名自动改名，类型/大小/内容校验，单文件上限 2GB。
- 收藏离线缓存：HTTPS 下 Service Worker 缓存收藏缩略图/预览图（上限 200 件），
  离线可看收藏；视频不缓存原文件。HTTP 访问时明确降级提示。
- 转码队列：流畅/均衡/高清三档，排队/暂停/取消/失败重试，同时只跑 1 个；
  暂停运行中任务恢复时从头转（界面如实标注）。
- 投屏：DLNA 电视 SSDP 发现 + AVTransport 推送播放；Chromecast 原生投屏未实现，
  非 DLNA 电视可用局域网播放链接二维码在电视浏览器打开（非原生投屏，链接限时限素材）。

## 数据与安全

- 原文件不复制、不静默改写；标签等元数据存本地 SQLite。评分/颜色/标签/收藏只改索引。
- 删除进系统回收站、可撤销、有操作记录；手机删除/上传权限按设备单独开启，默认关闭。
- 上传文件真实保存在导入目录（桌面显示完整路径，手机显示根目录名/相对路径），
  重名不覆盖；未完成分片留在数据目录 upload-tmp，7 天过期清理。
- 局域网服务仅监听内网，未配对设备无法访问素材接口；设备令牌只存哈希；
  证书私钥只存本机数据目录，不进仓库、不对外提供。
- 元数据可导出 JSON 并在新库按路径导入恢复。

## 已知限制

- Windows 安装包、真实 Windows 回收站、中文输入法、mpv 硬解矩阵需在 Windows 实机验证。
- HEIC / RAW 预览依赖 ffmpeg 解码能力，随捆绑构建而定。
- 自签 HTTPS 已实现，但真实 iPhone 证书信任/PWA 安装/离线、真实 DLNA 电视投屏待真机验证；
  Chromecast 原生投屏未实现（播放链接二维码为替代，非原生投屏）。
- AI 自动分类 / 人脸识别为 V2，未实现。
- 画中画为应用内小窗（主窗口内右下角），不是系统级置顶 PiP；最小化主窗口后小窗不可见。
- 关闭窗口默认最小化到系统托盘、局域网服务继续运行，可在设置中关闭；托盘行为需 Windows 实机验证，无托盘的平台上关闭即退出。
- 拖放归类只改索引（打标签/收藏/评分/颜色），不移动真实文件；移动/删除动真实文件，删除进回收站可撤销。

## Git 约定

按功能点提交，一笔 commit 一个功能，message 写清改动与验证结果，便于排查追踪。
