# ReelIsle

Windows Eagle 式本地图片 / 视频管理器：不复制原文件，索引多个本地文件夹，
支持相册 / 标签分组 / 评分 / 收藏 / 颜色标记 / 保存视图（智能文件夹）/ 搜索语法 /
说明与拍摄日期编辑 / 空间分布 / 查重合并 / 批量整理，
并通过局域网让手机扫码看图、播视频、改标签/评分/颜色、收藏、上传与（经授权）删除，
还能把素材投到 DLNA 电视。电脑是唯一数据源。产品规格见上级目录的《映屿-ReelIsle-产品与技术规格.md》。

Clean-room 原创实现：只参考 Piko 的交互模式与技术选型，不含 Piko / PicNest 代码。

## 技术栈

Kotlin 2.5 · Compose Multiplatform Desktop 1.13 · Material 3（主色珊瑚红 `#F4513C`（双帧映屿 logo））·
MediaMP 0.6 / libmpv · Coil 3.7 · AndroidX SQLite bundled 2.7.1（WAL / FTS5）·
Ktor Server 3.6.2（Netty + SSE）· 手机 PWA · ONNX Runtime 1.23.2（本地 AI）· Gradle 9.3.1 / jpackage

依赖版本锁定在 `gradle/libs.versions.toml`。MediaMP 与 Compose 版本成对升级。

## 构建与运行

需要 JDK 21。视频封面帧、元数据与转码调用 `ffmpeg` / `ffprobe`：
解析顺序为环境变量 `REELISLE_FFMPEG`/`REELISLE_FFPROBE` → 数据目录 `tools/` → 系统 PATH。
安装包不捆绑 FFmpeg（官方 Windows 精简构建约 110MB，会抵消包瘦身）；
「设置 → 工具」会明示检测状态，缺失时可一键引导下载固定版本
（gyan.dev 8.1.2 essentials，GPLv3，SHA-256 校验 + 断点续传，只安装
ffmpeg/ffprobe 与许可文件到数据目录）。

```powershell
.\gradlew.bat build        # 编译 + 测试
.\gradlew.bat run          # 运行桌面应用
```

命令行参数（开发 / 验证用）：

- `--data-dir=<路径>`：数据库与缓存目录（默认应用数据目录）
- `--add-root=<文件夹>`：启动时添加根目录并扫描
- `--seed-demo`：与 `--add-root` 配合时自动完成首扫

## Windows 打包

jpackage 只能在宿主系统打包，Windows 安装包必须在 Windows 上构建：

```powershell
.\gradlew.bat packageMsi createDistributable
iscc /DAppVersion=0.1.68 packaging\reelisle.iss
```

或使用仓库内 GitHub Actions workflow（`.github/workflows/windows-package.yml`，
windows-latest）。MSI 产物在 `build/compose/binaries/main/msi/`，
EXE 产物在 `build/installer/`。

版本为 `0.1.<git commit 数>`（可用 `-PreelisleVersion=x.y.z` 覆盖），
安装包文件名与应用内「设置 → 关于」显示一致。

- **EXE（主推）**：Inno Setup 打包，固定 AppId + 直接覆盖文件，
  同版本重装、新版升级、降级覆盖都可以直接装，无需先卸载，
  只保留一份卸载项。安装到 `%LOCALAPPDATA%\Programs\ReelIsle`（免管理员），
  数据目录 `%USERPROFILE%\.reelisle` 不受安装/卸载影响。
- **MSI**：jpackage/WiX，升级 UUID 已固定、版本随 commit 递增，
  新版可覆盖升级；但同版本重装/降级仍受 Windows Installer 规则限制
  （降级会被阻止并提示），这是 MSI 机制本身决定的。
- 两种包不要混装：装 EXE 时若检测到 MSI 版 ReelIsle，会先提示
  （静默安装时自动）卸载旧 MSI 程序再继续，避免双份安装；
  反之 MSI 不会移除 EXE 版。2026-12-14 之前的旧 0.1.0 包
  （随机升级 UUID）同样会被 EXE 安装程序检测并迁移卸载，
  无需手动卸载；库与设置始终保留。

## 局域网与手机端

- HTTPS 主入口（47822，自签证书，配对二维码指向它）+ HTTP 兼容入口（47821）：
  证书在本机生成并持久化，SAN 覆盖局域网 IP 与 localhost；私钥只存数据目录。
  手机首次需安装并信任证书（桌面「局域网」页有指纹与 iOS/Android 步骤）；
  旧 HTTP 配对不失效，页面提示一键迁移到 HTTPS 并保留设备与权限。
- 设备管理：已配对设备列表（首次/最近连接）、浏览/删除/上传三权限按设备开关、
  即时生效、单独撤销；删除与上传默认关闭，令牌只存哈希。
- 手机可看相册、评分、改颜色、打标签、收藏、编辑说明，与桌面经 SSE 同步；
  搜索支持与桌面相同的语法（tag:/rating:/type:/date:/color:/album: 等）；这些只改索引不动原文件。
- 手机上传：2MiB 分片断点续传到可配置导入目录（默认库内 Inbox，自动建根/索引），
  重名自动改名，类型/大小/内容校验，单文件上限 2GB。
- 收藏离线缓存：HTTPS 下 Service Worker 缓存收藏缩略图/预览图（上限 200 件），
  离线可看收藏；视频不缓存原文件。HTTP 访问时明确降级提示。
- 转码队列：流畅/均衡/高清三档，排队/暂停/取消/失败重试，同时只跑 1 个；
  暂停运行中任务恢复时从头转（界面如实标注）。
- 投屏：DLNA 电视 SSDP 发现 + AVTransport 推送播放；Chromecast 原生投屏未实现，
  非 DLNA 电视可用局域网播放链接二维码在电视浏览器打开（非原生投屏，链接限时限素材）。

## 本地 AI（分类 / 人脸 / OCR / 语义搜索）

全部在本机推理（ONNX Runtime CPU），不上传任何图片。模型不随仓库/安装包分发，
在「设置 → 本地 AI」按需下载到数据目录 `ai-models/`，可随时删除；未下载模型时
AI 明确未启用，不用启发式冒充。下载镜像优先、多源轮换、Range 断点续传，
SHA-256 校验通过后才启用。AI 索引存独立的 `ai.db`，与库索引分离，
可一键关闭并删除索引与模型，不影响原文件、正式标签与局域网数据。

- 自动分类：中文 CLIP 零样本建议（风景/人物/食物/建筑/动物/文档/截图/交通/植物/夜景），
  侧栏按类目筛选，详情与「AI 分类建议」页可逐条/批量接受或拒绝；
  接受才写正式标签，拒绝记录持久化、重扫不再建议同一项；
  结果标注来源模型与置信度。建议不移动、不删除原文件。
- 人脸聚类：YuNet 检测 + SFace 特征聚类成人物组；人物页可命名、合并、拆分、
  把误判素材移出（移出记录持久化，重新检测不会加回）、查看该人物全部素材。
- OCR：PP-OCRv4 中文检测+识别，文字建索引可搜索；长卡号/证件号与手机号
  在入库前遮蔽（只留末 4 位），详情页展示遮蔽后的文字与置信度。
- 语义搜索：搜索框在 AI 开启时融合文件名/标签精确匹配、OCR 文字匹配与
  中文 CLIP 语义匹配（如「一碗拉面」），结果标注 AI 来源数量；
  无模型/无向量时不做语义匹配，绝不用文件名冒充。
- 后台队列：导入/扫描后自动排队分类/人脸/OCR，只处理新增/变更素材
  （mtime+大小指纹），可暂停/继续、失败重试、重启断点续跑，进度在设置与状态栏可见。
  视频用封面帧做分类/人脸，OCR 只处理静态图片。

模型清单（名称 / 许可 / 大小 / 来源，校验和见设置页与 `ModelCatalog.kt`）：

| 用途 | 模型 | 许可 | 大小 | 来源 |
|---|---|---|---|---|
| 分类+语义 | Chinese-CLIP ViT-B/16（OFA-Sys，Xenova ONNX int8 量化）+ vocab.txt | Apache-2.0 | 190.8 MB + 0.1 MB | huggingface.co/Xenova/chinese-clip-vit-base-patch16（镜像 hf-mirror.com 优先） |
| 人脸 | YuNet 2023mar + SFace 2021dec（OpenCV Zoo） | MIT / Apache-2.0 | 0.2 MB + 38.7 MB | github.com/opencv/opencv_zoo（HF opencv 镜像优先） |
| OCR | PP-OCRv4 中文 det+rec+字典（PaddleOCR ONNX） | Apache-2.0 | 4.7 MB + 10.8 MB + 26 KB | huggingface.co/webnn/PP-OCRv4-ONNX（镜像优先） |

## 数据与安全

- 原文件不复制、不静默改写；标签等元数据存本地 SQLite。评分/颜色/标签/收藏只改索引。
- 删除进系统回收站、可撤销、有操作记录；手机删除/上传权限按设备单独开启，默认关闭。
- 上传文件真实保存在导入目录（桌面显示完整路径，手机显示根目录名/相对路径），
  重名不覆盖；未完成分片留在数据目录 upload-tmp，7 天过期清理。
- 局域网服务仅监听内网，未配对设备无法访问素材接口；设备令牌只存哈希；
  证书私钥只存本机数据目录，不进仓库、不对外提供。
- 元数据可导出 JSON（v3，含相册/标签分组/说明/拍摄日期）并在新库按路径导入恢复。
- 索引每 24 小时自动备份（保留 7 份，迁移/恢复前也备份，含校验清单）；
  设置中可手动备份与安排恢复（下次启动校验后替换，当前索引先备份）。
  备份含设备令牌哈希，请勿分享。
- 库健康检查（完整性/失效文件/哈希覆盖）、根目录重新定位、缓存分项白名单清理
  都在「设置 → 库与备份」；缓存清理只删可重新生成的缩略图/预览/帧/转码缓存。

## 已知限制

- Windows 安装包、真实 Windows 回收站、中文输入法、mpv 硬解矩阵需在 Windows 实机验证。
- HEIC / RAW 预览依赖 ffmpeg 解码能力；缺失时设置页明示并可引导下载（见上）。
- 自签 HTTPS 已实现，但真实 iPhone 证书信任/PWA 安装/离线、真实 DLNA 电视投屏待真机验证；
  Chromecast 原生投屏未实现（播放链接二维码为替代，非原生投屏）。
- 本地 AI 已实现（见上节）；Windows 实机推理性能、30k 素材索引耗时与分类/人脸准确率
  需在 Windows 实机与真实相册上验证。OCR 为轴对齐文本框，强旋转文字可能漏检；
  CLIP 置信度是类目间相对分数，不是绝对概率。
- 画中画为应用内小窗（主窗口内右下角），不是系统级置顶 PiP；最小化主窗口后小窗不可见。
- 关闭窗口默认最小化到系统托盘、局域网服务继续运行，可在设置中关闭；托盘行为需 Windows 实机验证，无托盘的平台上关闭即退出。
- 拖放归类只改索引（打标签/收藏/评分/颜色），不移动真实文件；移动/删除动真实文件，删除进回收站可撤销。
- 2026-12-13 全功能审计（docs/feature-audit-2026-12-13.md）后又完成优化 loop
  （docs/optimization-loop-2026-12-13.md）：82 个自动化测试全过；ONNX 原生库裁剪后
  MSI/EXE 分开分发；多库切换明确列为下一批，未在本批冒充。
  已知限制只剩真机项（Windows 托盘/输入法/mpv 硬解、iPhone 证书信任与 PWA、真实 DLNA 电视、
  真实 1TB 库与 30k 滚动帧率、SmartScreen、用户网络下载速度）。Chromecast 原生投屏未实现。

## Git 约定

按功能点提交，一笔 commit 一个功能，message 写清改动与验证结果，便于排查追踪。
