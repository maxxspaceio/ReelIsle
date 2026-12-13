# 映屿 ReelIsle 优化 loop（2026-12-13）

基线：main 42 笔，73 个自动化测试全过；本机复跑 30k 合成库 search 17ms / list30k 159ms。
Windows CI 49018150467 成功，artifact 约 402MB（MSI+EXE 两份同载荷）。
口径：先测后改；每项写问题、证据、改法、验证与前后指标；本环境能验证的清零，
真机项单列不冒充。多库切换动 Main/AppState/LAN 生命周期且需备份先行，本批明确列下一批。

## 性能

| 问题 | 证据 | 改法 | 验证/指标 |
|---|---|---|---|
| 30k 只有 search/list 两项指标 | RepositoryTest.perfSmoke30kQuery | 新增 OptimizationPerfTest：启动打开、首屏页、搜索、筛选、排序、智能文件夹、查重分组、folderCounts、内存增量，重复取中位数 | 前后同机同数据对比，见文末 |
| 资产查询 LEFT JOIN 标签后 GROUP BY 全表 | SqliteLibraryRepository.assetFrom | 标签改相关子查询 group_concat；补 status+added/media/root/size/rating/color 复合索引 | 30k list/filter/sort 前后 |
| folderCounts 全表载入内存逐行算 | folderCounts() | SQL 聚合父目录计数 | 30k 前后 |
| 进度回调逐文件切 Main | AppState 扫描/哈希回调 | 100ms 节流合并；扫描/哈希可取消，取消后状态一致 | 单元+UI 路径 |
| ONNX jar 含全平台原生库（72MB，mac dSYM 占大头） | onnxruntime-1.23.2.jar 内容 | Gradle 生成裁剪 jar（只留 win-x64+linux-x64），compileOnly 原 jar、runtime 用裁剪版；CI 校验裁剪 jar 不含 osx/aarch64 | artifact 前后体积 |
| MSI+EXE 同 artifact 重复下载 | workflow upload-artifact 单个 | 拆 reelisle-windows-msi / -exe 两个 artifact + 体积报告 | CI artifact 列表 |
| ffmpeg 缺失时视频功能静默失效 | MediaProbe/Thumbnails/Transcode 直接调 PATH | 工具解析顺序 env→数据目录 tools→PATH；设置页状态+一键下载（固定版本、SHA-256、Range 续传、只解压 ffmpeg/ffprobe+许可）；缺失时界面明示 | 下载器单测（续传/校验/解压白名单） |

## UI/UX

| 问题 | 改法 |
|---|---|
| 无快捷键帮助 | ? / F1 打开帮助面板，列全部快捷键；弹窗时全局快捷键不穿透 |
| 空/加载/错误状态分散 | 统一 EmptyState 组件（图标/说明/下一步动作），库/相册/空间/搜索无结果/无模型/离线接入 |
| 设置页一长列 | 分组：库与备份、局域网、本地 AI、工具（ffmpeg）、外观与行为；健康/缓存/备份卡片 |
| 批量范围提示 | 批量栏显示数量与当前视图范围；危险确认含数量、后果、可撤销性 |
| 无障碍 | 焦点可见边框、图标按钮 contentDescription、对比度提升（Muted/Faint）、键盘全路径 |
| 窗口窄/DPI | 侧栏可折叠、详情面板窄窗隐藏可开关、最小窗口尺寸 |
| PWA | 加载骨架、错误重试按钮、权限说明、相册入口、说明编辑 |

## 补充功能

| 功能 | 数据 | 用户路径 |
|---|---|---|
| 真相簿 | albums+album_assets | 侧栏新建/重命名/删除、拖放/右键/批量加入、详情所属相册、手机可见、搜索 album:、导出 v3 |
| 标签分组 | tag_groups+members；标签 rename/merge/delete | 侧栏分组折叠、组内标签筛选、计数去重 |
| 保存视图 | smart_folders rule v2 信封（filter+sort+layout），兼容 v1 | 保存当前视图含排序/布局/相簿/根目录，编辑/复制/重命名 |
| 搜索语法 | 纯解析层→AssetFilter 扩展 | tag:/rating:/type:/date:/color:/fav:/ext:/size:/album:，提示与错误定位，错误退化关键词 |
| 重复合并 | dup_ignores；merge 操作 | 推荐保留（分辨率/大小/标签评分）、元数据汇入、其余进回收站可撤销、忽略组、禁止删全部 |
| 空间分布 | SQL 聚合 | 按文件夹/类型/扩展名/年月条形图，点击钻取筛选，可释放空间 |
| 说明/拍摄日期 | asset_user_meta(caption, taken_override) | 详情编辑、搜索可找回、改日期只改索引标注、rescan 不丢、批量偏移 |
| 库健康 | 只读聚合 | integrity/quick check、missing 清单、哈希覆盖、缓存分项 |
| 重新定位 | relocateRoot | 根目录搬家改路径保留标签相册，校验重叠/不存在 |
| 缓存清理 | 分项统计+白名单清理 | 只清 thumbs/previews/frames/transcode，显示释放量 |
| 自动备份/恢复 | VACUUM INTO+manifest+保留 7 份 | 启动超 24h 自动、手动、恢复暂存下次启动生效、损坏拒绝、恢复前备份 |
| 迁移框架 | user_version 顺序迁移+迁移前备份 | 旧库打开升级测试 |
| 多库 | — | 下一批（不在本批冒充） |

## 结果

- 性能前后（30k 合成库，同机中位数，ms）：
  open 23→41（迁移检查+索引创建，噪音区间）；firstPage 114→1；
  search 26→1；filter 7→5；tag 67→3；sortSize 140→2；sortName 38→2；
  smart 12→14；dup 72→20；folder 75→19；total 31→27；
  list30k 312→212；memDelta 74→46MB。
  关键改法：两阶段 ID 查询（先索引选 ID 再水合整页）、复合索引、
  folderCounts/空间分布 SQL 聚合。首屏/搜索/标签/排序为数量级改善。
- 包体积前后：优化前单 artifact 421,022,005B / 401.52MiB（MSI+EXE 两份）。
  优化后 ONNX 裁剪（剔除 macOS dSYM/aarch64 约 240MiB 未压缩原生库）
  且 MSI/EXE 分开 artifact。Windows CI 49126039516 成功：
  reelisle-windows-msi 149,614,753B / 142.68MiB，
  reelisle-windows-exe 149,882,028B / 142.94MiB
  （单安装包下载量较优化前约 200MiB/份下降约 29%，
  较双份合包 401.52MiB 下降约 64%）。
- 测试：82 个自动化测试全过（原 73 + OptimizationTest 5 +
  OptimizationPerfTest 1 + OptimizationLanTest 3），本地全量通过，
  Windows CI 49126039516 成功。
- 截图：screenshots-optimize/（示例数据，Xvfb 实机渲染逐张检查无遮挡溢出）。
- 多库切换：下一批。
- 真机项：Windows 托盘/IME/mpv 硬解/回收站/SmartScreen/30k 滚动帧率/1TB；
  iPhone 证书信任/PWA/上传；真实 DLNA 电视；用户网络镜像与 ffmpeg 下载速度。
