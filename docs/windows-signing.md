# Windows 安装包签名与 Chrome 下载拦截

## 现象

Chrome 下载 `ReelIsle-0.1.x.exe` 时提示「由于该文件具有危险性，
Chrome 阻止了这次下载」。

## 结论：是什么导致的

不是某个功能改动「有毒」，而是下载信誉（reputation）问题叠加：

1. **安装包未签名**。Chrome Safe Browsing 与 Windows SmartScreen 都看
   发布者信誉 + 文件哈希信誉。未签名文件每个新版本哈希都不同，
   信誉从零开始；下载量又极低（GitHub Actions artifact），于是被
   判为「不常见/危险」下载。微软文档明确：未签名文件每个更新都要
   重新积累信誉。
2. **换 Inno Setup 后行为更像「会改系统的安装器」**：扫描卸载注册表、
   静默卸载旧 MSI、检测并关闭运行中的应用。都是正当迁移行为，
   但对启发式扫描不友好。本轮已去掉隐藏 `cmd.exe` + tasklist 重定向
   检测（改窗口标题查找），补齐了完整的 VersionInfo（产品名/公司/
   版本/版权/原始文件名）；注册表扫描与旧版迁移保留，因为去掉会
   出现双份安装。
3. 应用本体里的 PowerShell COM 文件选择器 shim 在压缩包内，
   Chrome 下载扫描看不到，不影响下载判定（运行时杀软另说）。

换句话说：MSI 时代同样未签名，只是当时没触发或信誉判定不同；
Inno 化 + 频繁新哈希把问题暴露出来。

## 彻底解决：代码签名（需要 Maxx 决策/付费）

查证自微软官方文档（2026-12）：

| 方案 | 成本 | 效果 |
| --- | --- | --- |
| Azure Artifact Signing（原 Trusted Signing） | 约 $9.99/月 | 微软推荐的非商店分发签名；组织限美/加/欧盟/英国，个人限美/加。签名后信誉随下载积累，**不是立即免警告**，但跨版本继承发布者信誉 |
| OV 证书（DigiCert/Sectigo 等 CA） | 约 $150–300/年（另需硬件令牌/云 HSM 存私钥） | 全球可申请；效果同上，信誉逐步积累 |
| EV 证书 | $400+/年 | 2024 年起不再有 SmartScreen 即时放行，微软明确说为此多花钱不值得 |
| Microsoft Store（MSIX） | 免费，商店重签名 | 无 SmartScreen 警告，但要走商店上架流程 |
| 自签名 | 免费 | 对公众分发无效，仍会被拦 |

来源：
- https://learn.microsoft.com/en-us/windows/apps/package-and-deploy/code-signing-options
- https://learn.microsoft.com/en-us/windows/apps/package-and-deploy/smartscreen-reputation

注意：签名也不能保证第一天就不警告；它保证的是信誉能跨版本积累，
而不是每版从零开始。签名应在 CI 里对最终 EXE 做（Inno 的 SignTool
或 signtool），私钥不能进仓库。

## 临时绕过（当前）

- Chrome 下载栏/下载页对该文件选「保留」/「仍要保留」。
- 或把 EXE 放进 zip 分发再下载（GitHub artifact 本身就是 zip；
  解压后的 EXE 运行时仍可能有 SmartScreen 提示，选「更多信息 →
  仍要运行」）。
- 不要关 Safe Browsing / Defender 来绕过。

## 误报申诉

- Google Safe Browsing 误报报告：
  https://safebrowsing.google.com/safebrowsing/report_error/
  附文件 SHA-256、下载 URL、警告原文截图。
- 若用自有域名分发，在 Search Console 的「安全问题」报告里对
  「不常见下载」请求复审；GitHub 分发没有这个入口，主要靠信誉积累。
- Defender 误报走微软样本提交（开发者误报通道），与 Chrome 是两条线。
