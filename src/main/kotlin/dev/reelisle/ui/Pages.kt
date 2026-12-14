package dev.reelisle.ui

import androidx.compose.foundation.Image
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.reelisle.ai.ModelCatalog
import dev.reelisle.core.AppVersion
import dev.reelisle.model.Asset
import dev.reelisle.model.DupGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
private fun PageHeader(title: String, subtitle: String, action: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineSmall)
            Text(subtitle, color = Muted, fontSize = 12.sp)
        }
        action()
    }
}

@Composable
private fun Card(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Panel,
        modifier = modifier.border(1.dp, Line, RoundedCornerShape(14.dp)),
    ) { Column(Modifier.padding(18.dp)) { content() } }
}

// ---------------------------------------------------------------- LAN

@Composable
private fun PermissionSwitch(
    label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Muted, fontSize = 12.sp)
        Spacer(Modifier.width(6.dp))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

private fun transcodeStatusText(job: dev.reelisle.lan.TranscodeJob): String {
    val preset = when (job.preset) {
        "smooth" -> "流畅"
        "hd" -> "高清"
        else -> "均衡"
    }
    val status = when (job.status) {
        "queued" -> "排队中（第 ${job.queuePosition} 个）"
        "running" -> "转码中 ${(job.progress * 100).toInt()}%"
        "paused" -> "已暂停（继续时从头转）"
        "cancelled" -> "已取消"
        "done" -> "已完成"
        "failed" -> "失败${job.error?.let { "：$it" } ?: ""}"
        else -> job.status
    }
    return "$preset · $status"
}

@Composable
fun LanPage(state: AppState, modifier: Modifier) {
    LaunchedEffect(Unit) { state.loadCertInfo() }
    LaunchedEffect(Unit) {
        while (true) {
            state.refreshTranscodeJobs()
            kotlinx.coroutines.delay(2000)
        }
    }
    Column(modifier) {
        PageHeader("局域网", "手机与电脑在同一 Wi-Fi 下扫码配对（HTTPS），即可看图、播视频、打标收藏。") {
            Button(onClick = { state.toggleLan() }, shape = RoundedCornerShape(10.dp)) {
                Text(if (state.lanRunning) "停止服务" else "启动服务")
            }
        }
        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(10.dp).clip(CircleShape)
                                .background(if (state.lanRunning) Color(0xFF4CAF7D) else Faint)
                        )
                        Spacer(Modifier.width(9.dp))
                        Text(
                            when {
                                !state.lanRunning -> "服务未启动"
                                state.lanHttpsPort > 0 ->
                                    "服务运行中 · HTTPS ${state.lanHttpsPort} · HTTP 兼容 ${state.lanPort}"
                                else -> "服务运行中 · 仅 HTTP ${state.lanPort}（HTTPS 端口被占用）"
                            },
                            fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                        )
                        Spacer(Modifier.weight(1f))
                        val addr = remember(state.lanRunning) { state.lan.lanAddress() }
                        Text(
                            when {
                                addr != null && state.lanRunning && state.lanHttpsPort > 0 ->
                                    "https://$addr:${state.lanHttpsPort}"
                                addr != null && state.lanRunning -> "http://$addr:${state.lanPort}"
                                else -> "仅局域网可访问，未配对设备无法读取素材"
                            },
                            color = Muted, fontSize = 12.sp,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val url = state.pairingUrl
                        if (url != null) {
                            val qr = remember(url) { qrBitmap(url) }
                            Image(qr, "配对二维码", Modifier.size(196.dp).clip(RoundedCornerShape(10.dp))
                                .background(Color.White).padding(8.dp))
                        } else {
                            Box(
                                Modifier.size(196.dp).clip(RoundedCornerShape(10.dp)).background(Panel2)
                                    .border(1.dp, Line, RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(Icons.Filled.Devices, null, tint = Faint, modifier = Modifier.size(36.dp))
                                    Spacer(Modifier.height(8.dp))
                                    Text("生成配对码后显示二维码", color = Muted, fontSize = 12.sp)
                                }
                            }
                        }
                        Spacer(Modifier.width(22.dp))
                        Column(Modifier.weight(1f)) {
                            Text("扫码配对手机", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "二维码指向 HTTPS 入口。首次打开手机会提示证书不受信任，按下方步骤安装并信任证书后即可正常使用（PWA 安装与离线缓存也需要 HTTPS）。配对码一次性使用、短时有效；删除与上传权限默认关闭，可在下方按设备单独开启。",
                                color = Muted, fontSize = 13.sp,
                            )
                            state.pairingCode?.let { code ->
                                Spacer(Modifier.height(12.dp))
                                Text("配对码", color = Faint, fontSize = 11.sp)
                                Text(code, fontSize = 26.sp, fontWeight = FontWeight.Bold, color = BrandBright)
                                var nowMs by remember(code) { mutableStateOf(System.currentTimeMillis()) }
                                LaunchedEffect(code) {
                                    while (true) {
                                        nowMs = System.currentTimeMillis()
                                        if (nowMs >= state.pairingExpiresAtMs) break
                                        kotlinx.coroutines.delay(1000)
                                    }
                                }
                                val remainSec = ((state.pairingExpiresAtMs - nowMs) / 1000).coerceAtLeast(0)
                                Text(
                                    if (remainSec > 0) {
                                        "有效期剩余 ${remainSec / 60}:${"%02d".format(remainSec % 60)}，一次性使用"
                                    } else {
                                        "配对码已过期，请重新生成"
                                    },
                                    color = if (remainSec > 0) Muted else MaterialTheme.colorScheme.error,
                                    fontSize = 12.sp,
                                )
                                state.pairingUrl?.let { url ->
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(url, color = Muted, fontSize = 12.sp,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        CopyButton(url, "复制链接")
                                    }
                                }
                            }
                            Spacer(Modifier.height(14.dp))
                            Button(onClick = { state.newPairingCode() }, shape = RoundedCornerShape(10.dp)) {
                                Text(if (state.pairingCode == null) "生成配对码" else "重新生成")
                            }
                        }
                    }
                }
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("HTTPS 证书（自签）", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        Spacer(Modifier.weight(1f))
                        OutlinedButton(
                            onClick = { state.regenerateCertificate() },
                            shape = RoundedCornerShape(10.dp),
                        ) { Text("重新生成证书") }
                    }
                    Spacer(Modifier.height(8.dp))
                    val cert = state.certInfo
                    if (cert == null) {
                        Text("证书将在服务启动时自动生成并保存在本机数据目录，私钥不离开这台电脑。",
                            color = Muted, fontSize = 13.sp)
                    } else {
                        Text("SHA-256 指纹（与手机上看到的证书指纹核对一致再信任）",
                            color = Faint, fontSize = 11.sp)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                cert.fingerprintSha256, fontSize = 12.sp, color = BrandBright,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                modifier = Modifier.weight(1f),
                            )
                            CopyButton(cert.fingerprintSha256, "复制指纹")
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "有效期至 ${fmtDate(cert.notAfterMs)}" +
                                (if (cert.expiresSoon) "（即将到期，服务启动时会自动换新，手机需重新信任）" else "") +
                                " · 覆盖地址 ${cert.sanIps.joinToString("、")}" +
                                (if (cert.sanDns.isNotEmpty()) " · ${cert.sanDns.joinToString("、")}" else ""),
                            color = Muted, fontSize = 12.sp,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "手机首次信任步骤：先用手机浏览器打开 HTTP 兼容地址 " +
                            (state.lan.httpBaseUrl() ?: "http://电脑局域网IP:${state.lanPort}") +
                            " ，在页面顶部点「安装证书」。" +
                            "iPhone：下载描述文件后到「设置 > 通用 > VPN 与设备管理」安装，" +
                            "再到「设置 > 通用 > 关于本机 > 证书信任设置」开启完全信任（只安装不开启仍会报错）。" +
                            "Android：下载 .cer 后在「设置 > 安全 > 加密与凭据 > 安装证书 > CA 证书」中安装" +
                            "（不同品牌路径略有差异）；部分 Android 浏览器仍可能提示，可核对指纹后继续访问。" +
                            "也可以不安装证书、核对指纹后在浏览器警告页选择继续，但 PWA 安装与离线缓存可能不可用。",
                        color = Muted, fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "以前用 HTTP 配对的手机不会失效：HTTP 入口继续可用，手机页面顶部会出现迁移提示，" +
                            "点一下即可带着原设备与权限切到 HTTPS，无需重新配对。证书过期或电脑局域网 IP 变化时会自动换新证书。",
                        color = Muted, fontSize = 12.sp,
                    )
                }
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Text("手机上传导入目录", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        state.uploadInboxPath ?: "加载中…",
                        fontSize = 13.sp, color = BrandBright,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "手机上传的照片/视频真实保存在这个目录" +
                            (if (state.uploadInboxCustom) "（自定义）" else "（默认：库内 Inbox，无库时在数据目录并自动建根）") +
                            "，保存后自动扫描索引；重名自动改名不覆盖。上传权限按设备单独开启、默认关闭，在下方设备卡里打开。" +
                            "支持断点续传：中断后在手机上重新选择同一文件即可从已传分片继续。",
                        color = Muted, fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = { state.chooseUploadInbox() },
                            shape = RoundedCornerShape(10.dp),
                        ) { Text("更改目录") }
                        if (state.uploadInboxCustom) {
                            TextButton(onClick = { state.resetUploadInbox() }) { Text("恢复默认") }
                        }
                    }
                }
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Text("转码队列", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "手机选档位（流畅 720p / 均衡 1080p / 高清 1080p 高码率）后由电脑转码。" +
                            "同时只跑 1 个且限制线程，避免拖慢浏览。暂停运行中的任务会停止转码，恢复时从头转（已缓存的不受影响）。",
                        color = Muted, fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    if (state.transcodeJobs.isEmpty()) {
                        Text("暂无转码任务。", color = Muted, fontSize = 13.sp)
                    }
                    if (state.transcodeJobs.size > 12) {
                        Text("共 ${state.transcodeJobs.size} 个任务，仅显示最近 12 个",
                            color = Faint, fontSize = 11.sp)
                    }
                    state.transcodeJobs.take(12).forEach { job ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    job.fileName.ifEmpty { "素材 ${job.assetId}" },
                                    fontSize = 13.sp, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    transcodeStatusText(job),
                                    color = Muted, fontSize = 12.sp,
                                )
                            }
                            when (job.status) {
                                "queued", "running" -> {
                                    TextButton(onClick = { state.transcodeControl(job, "pause") }) {
                                        Text("暂停")
                                    }
                                    TextButton(onClick = { state.transcodeControl(job, "cancel") }) {
                                        Text("取消", color = MaterialTheme.colorScheme.error)
                                    }
                                }
                                "paused" -> {
                                    TextButton(onClick = { state.transcodeControl(job, "resume") }) {
                                        Text("继续")
                                    }
                                    TextButton(onClick = { state.transcodeControl(job, "cancel") }) {
                                        Text("取消", color = MaterialTheme.colorScheme.error)
                                    }
                                }
                                "failed", "cancelled" -> {
                                    TextButton(onClick = { state.transcodeControl(job, "retry") }) {
                                        Text("重试")
                                    }
                                }
                            }
                        }
                        if (job.status == "running") {
                            androidx.compose.material3.LinearProgressIndicator(
                                progress = { job.progress.toFloat().coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("投屏到电视", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        Spacer(Modifier.weight(1f))
                        OutlinedButton(
                            onClick = { state.discoverCast() },
                            enabled = !state.castSearching,
                            shape = RoundedCornerShape(10.dp),
                        ) { Text(if (state.castSearching) "发现中…" else "发现 DLNA 电视") }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "DLNA 电视可由手机直接推送播放（手机详情页「投屏」）。" +
                            "Chromecast 原生投屏未实现（需 Google Cast 生态，无法诚实提供）；" +
                            "非 DLNA 电视可用手机生成的局域网播放链接二维码在电视浏览器打开——那不是原生投屏。",
                        color = Muted, fontSize = 12.sp,
                    )
                    if (state.castSearched && state.castDevices.isEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text("未发现 DLNA 设备。确认电视与电脑在同一局域网，且电视已开启 DLNA / 媒体共享 / 屏幕镜像中的 DLNA 选项。",
                            color = Muted, fontSize = 12.sp)
                    }
                    state.castDevices.forEach { device ->
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Devices, null, tint = BrandBright,
                                modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(device.name, fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold)
                                Text(
                                    listOfNotNull(device.manufacturer, device.model)
                                        .joinToString(" · ").ifEmpty { device.controlUrl },
                                    color = Muted, fontSize = 12.sp,
                                )
                            }
                        }
                    }
                }
            }
            item {
                Text("已配对设备", fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                    modifier = Modifier.padding(top = 6.dp))
            }
            if (state.devices.isEmpty()) {
                item { Text("还没有配对的手机。", color = Muted, fontSize = 13.sp) }
            }
            items(state.devices, key = { it.id }) { device ->
                Card(Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Devices, null, tint = BrandBright, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(device.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text(
                                "首次配对 ${fmtDate(device.pairedAt)}" +
                                    (device.lastSeenAt?.let { " · 最近连接 ${fmtDate(it)}" } ?: " · 尚未连接") +
                                    if (device.revoked) " · 已撤销" else "",
                                color = Muted, fontSize = 12.sp,
                            )
                        }
                        TextButton(onClick = { state.revokeDevice(device) }, enabled = !device.revoked) {
                            Text("撤销配对", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PermissionSwitch("浏览", device.canBrowse, !device.revoked) {
                            state.setDevicePermissions(device, it, device.canDelete, device.canUpload)
                        }
                        PermissionSwitch("删除（进回收站）", device.canDelete, !device.revoked) {
                            state.setDevicePermissions(device, device.canBrowse, it, device.canUpload)
                        }
                        PermissionSwitch("上传到电脑", device.canUpload, !device.revoked) {
                            state.setDevicePermissions(device, device.canBrowse, device.canDelete, it)
                        }
                    }
                    Text(
                        "权限改动即时生效；删除与上传默认关闭。撤销后该手机立即失去访问，需重新扫码配对。令牌在电脑上只存哈希。",
                        color = Faint, fontSize = 11.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

// ---------------------------------------------------------------- duplicates

@Composable
fun DuplicatesPage(state: AppState, modifier: Modifier) {
    Column(modifier) {
        PageHeader("重复", "精确重复按 SHA256，近似重复按感知哈希分组；删除前请确认保留哪一份。") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { state.loadDuplicates() }, shape = RoundedCornerShape(10.dp)) {
                    Text("刷新分组")
                }
                Button(onClick = { state.computeHashesAndLoad() }, shape = RoundedCornerShape(10.dp)) {
                    Icon(Icons.Filled.ContentCopy, null, Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("计算哈希并查重")
                }
            }
        }
        if (state.dupChecked.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(12.dp)).background(Panel2)
                    .border(1.dp, Line, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("已勾选 ${state.dupChecked.size} 个副本", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { state.dupChecked = emptySet() }) { Text("清空勾选") }
                Button(
                    onClick = { state.askDelete(state.dupChecked, "每组未勾选的素材会保留。") },
                    shape = RoundedCornerShape(9.dp),
                ) { Text("删除勾选副本") }
            }
        }
        if (!state.dupLoaded) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Filled.ContentCopy, null, tint = Faint, modifier = Modifier.size(42.dp))
                    Spacer(Modifier.height(12.dp))
                    Text("先计算哈希，再查看重复分组", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Text("哈希在后台计算，不影响浏览；进度显示在底部状态栏。", color = Muted, fontSize = 13.sp)
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = { state.computeHashesAndLoad() }, shape = RoundedCornerShape(10.dp)) {
                        Text("计算哈希并查重")
                    }
                }
            }
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("精确重复 ${state.dupExact.size} 组 · 近似重复 ${state.dupApprox.size} 组",
                            fontWeight = FontWeight.SemiBold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        if (state.dupIgnoredCount > 0) {
                            TextButton(onClick = { state.clearIgnoredDuplicates() }) {
                                Text("恢复已忽略（${state.dupIgnoredCount} 组）")
                            }
                        }
                        TextButton(onClick = { state.checkExtraDuplicates() }) {
                            Text("勾选每组多余副本")
                        }
                    }
                }
                if (state.dupExact.isEmpty() && state.dupApprox.isEmpty()) {
                    item { Text("没有发现重复素材。", color = Muted, fontSize = 13.sp) }
                }
                items(state.dupExact, key = { "exact-${it.key}" }) { group -> DupGroupCard(state, group, "精确重复") }
                items(state.dupApprox, key = { "approx-${it.key}" }) { group -> DupGroupCard(state, group, "近似重复") }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }
}

@Composable
private fun DupGroupCard(state: AppState, group: DupGroup, label: String) {
    Card(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = BrandBright, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(10.dp))
            Text("${group.assets.size} 个文件", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Spacer(Modifier.weight(1f))
            Text("可释放 ${fmtBytes(group.assets.drop(1).sumOf { it.sizeBytes })}", color = Muted, fontSize = 12.sp)
            Spacer(Modifier.width(10.dp))
            OutlinedButton(onClick = { state.ignoreDuplicateGroup(group) }, shape = RoundedCornerShape(9.dp)) {
                Text("忽略此组", fontSize = 12.sp)
            }
            Spacer(Modifier.width(8.dp))
            Button(onClick = { state.mergeDuplicateGroup(group) }, shape = RoundedCornerShape(9.dp)) {
                Text("合并到保留项", fontSize = 12.sp)
            }
        }
        Text(
            "推荐保留第一份（分辨率→评分→收藏→标签→大小排序）；合并会把其余副本的标签/评分/收藏/颜色/说明/相册汇入保留项，其余进回收站且可撤销，绝不删全部副本。",
            color = Muted, fontSize = 11.sp,
        )
        Spacer(Modifier.height(12.dp))
        group.assets.forEachIndexed { index, asset ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                    .background(if (index == 0) Panel2 else Color.Transparent)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(
                    checked = asset.id in state.dupChecked,
                    onCheckedChange = { checked ->
                        state.toggleDuplicateChecked(asset.id, checked)
                    },
                )
                DupThumb(state, asset)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(asset.fileName, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (index == 0) {
                            Spacer(Modifier.width(8.dp))
                            Text("推荐保留", color = BrandBright, fontSize = 11.sp,
                                modifier = Modifier.clip(RoundedCornerShape(50)).background(Panel3)
                                    .padding(horizontal = 8.dp, vertical = 2.dp))
                        }
                    }
                    Text(asset.absolutePath, color = Faint, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        listOfNotNull(
                            if (asset.width != null && asset.height != null) "${asset.width}×${asset.height}" else null,
                            fmtBytes(asset.sizeBytes),
                            fmtDate(asset.mtimeMs),
                            if (asset.tags.isNotEmpty()) asset.tags.joinToString(" ") { "#$it" } else null,
                        ).joinToString(" · "),
                        color = Muted, fontSize = 11.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun DupThumb(state: AppState, asset: Asset) {
    var thumb by remember(asset.id) { mutableStateOf<File?>(null) }
    LaunchedEffect(asset.id) {
        thumb = withContext(Dispatchers.IO) {
            try { state.repo.thumbnailPath(asset, 256)?.toFile() } catch (e: Exception) { null }
        }
    }
    val file = thumb ?: if (asset.mediaType != "video") File(asset.absolutePath) else null
    Box(
        Modifier.size(54.dp).clip(RoundedCornerShape(8.dp)).background(Panel3),
        contentAlignment = Alignment.Center,
    ) {
        if (file != null) AsyncImage(file, asset.fileName, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Filled.Movie, null, tint = Faint, modifier = Modifier.size(20.dp))
    }
}

// ---------------------------------------------------------------- operations

@Composable
fun OperationsPage(state: AppState, modifier: Modifier) {
    Column(modifier) {
        PageHeader("操作记录", "删除、移动、重命名与整理操作都有记录，可撤销最近的操作。") {
            Button(onClick = { state.undoLatest() }, shape = RoundedCornerShape(10.dp)) { Text("撤销最近操作") }
        }
        if (state.operations.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Filled.History, null, tint = Faint, modifier = Modifier.size(42.dp))
                    Spacer(Modifier.height(12.dp))
                    Text("还没有操作记录", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 22.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(state.operations, key = { it.id }) { op ->
                    Card(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(op.summary, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${fmtDate(op.createdAt)} · ${op.actor} · ${op.itemCount} 项 · " + when (op.status) {
                                        "done" -> "已完成"
                                        "undone" -> "已撤销"
                                        "partial" -> "部分失败"
                                        "failed" -> "失败"
                                        else -> op.status
                                    },
                                    color = Muted, fontSize = 12.sp,
                                )
                            }
                            if (op.status == "done" || op.status == "partial") {
                                OutlinedButton(onClick = { state.undo(op) }, shape = RoundedCornerShape(9.dp)) {
                                    Text("撤销")
                                }
                            } else if (op.status == "undone") {
                                Icon(Icons.Filled.Check, null, tint = Faint, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }
}

// ---------------------------------------------------------------- settings

@Composable
fun SettingsPage(state: AppState, modifier: Modifier) {
    var stats by remember { mutableStateOf<Pair<Long, Long>?>(null) }
    LaunchedEffect(state.totalCount) {
        stats = withContext(Dispatchers.IO) { try { state.cacheStats() } catch (e: Exception) { null } }
        state.loadHealthAndCaches()
    }
    Column(modifier) {
        PageHeader("设置", "库与备份 · 工具 · 本地 AI · 外观与行为。原文件不会被 ReelIsle 复制或上传。")
        LazyColumn(
            Modifier.weight(1f).widthIn(max = 920.dp).fillMaxWidth()
                .align(Alignment.CenterHorizontally).padding(horizontal = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item { SettingsGroupLabel("外观与行为") }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Text("外观", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Spacer(Modifier.height(6.dp))
                    Text("深色适合看图，浅色适合白天整理；跟随系统会随 Windows 主题切换。选择会保存，重启后恢复。",
                        color = Muted, fontSize = 12.sp)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pill("深色", UiPrefs.themeMode == ThemeMode.Dark) { UiPrefs.updateThemeMode(ThemeMode.Dark) }
                        Pill("浅色", UiPrefs.themeMode == ThemeMode.Light) { UiPrefs.updateThemeMode(ThemeMode.Light) }
                        Pill("跟随系统", UiPrefs.themeMode == ThemeMode.System) { UiPrefs.updateThemeMode(ThemeMode.System) }
                    }
                    Spacer(Modifier.height(18.dp))
                    Text("窗口与托盘", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("关闭窗口时最小化到系统托盘", fontSize = 14.sp)
                            Text(
                                if (UiPrefs.trayAvailable) {
                                    "开启后点关闭只隐藏窗口到托盘；局域网服务保持当前状态（不会自动启动），" +
                                        "从托盘菜单可重新打开或真正退出。关闭此项则点关闭直接退出应用。"
                                } else {
                                    "系统托盘不可用" +
                                        (UiPrefs.trayUnavailableReason?.let { "（$it）" } ?: "") +
                                        "，此项已禁用：点关闭将直接退出应用，避免窗口隐藏后无法找回。"
                                },
                                color = if (UiPrefs.trayAvailable) Muted else Warning,
                                fontSize = 12.sp,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = UiPrefs.effectiveCloseToTray,
                            onCheckedChange = { UiPrefs.updateCloseToTray(it) },
                            enabled = UiPrefs.trayAvailable,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "网格密度（瀑布流列宽 ${UiPrefs.densityDp.toInt()}dp · 网格约 ${(UiPrefs.densityDp * 0.9f).toInt()}dp，也可 Ctrl+滚轮调节）",
                        fontSize = 14.sp,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("小", color = Faint, fontSize = 12.sp)
                        androidx.compose.material3.Slider(
                            value = UiPrefs.densityDp,
                            onValueChange = { UiPrefs.updateDensity(it) },
                            valueRange = 120f..360f,
                            steps = 23,
                            colors = androidx.compose.material3.SliderDefaults.colors(
                                thumbColor = BrandBright,
                                activeTrackColor = BrandSoft,
                                inactiveTrackColor = Panel3,
                            ),
                            modifier = Modifier.width(420.dp).padding(horizontal = 10.dp),
                        )
                        Text("大", color = Faint, fontSize = 12.sp)
                        Spacer(Modifier.width(12.dp))
                        TextButton(onClick = { UiPrefs.updateDensity(210f) }) {
                            Text("恢复默认 210", fontSize = 12.sp)
                        }
                    }
                }
            }

            item { SettingsGroupLabel("库与备份") }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Settings, null, tint = BrandBright, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Text("库统计", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    }
                    Spacer(Modifier.height(12.dp))
                    StatRow("素材总数", "${state.totalCount}")
                    StatRow("根目录", "${state.roots.size} 个（在线 ${state.roots.count { it.status != "offline" }}）")
                    StatRow("标签", "${state.tags.size} 个")
                    StatRow("智能文件夹 / 保存视图", "${state.smartFolders.size} 个")
                    StatRow("相册", "${state.albums.size} 个")
                    StatRow("标签分组", "${state.tagGroups.size} 个")
                    StatRow("数据目录", state.repo.dataDir.toString())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                        TextButton(onClick = {
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(state.repo.dataDir.toString()))
                            state.message = "数据目录路径已复制"
                        }) { Text("复制路径", fontSize = 12.sp) }
                        TextButton(onClick = {
                            runCatching {
                                java.awt.Desktop.getDesktop().open(state.repo.dataDir.toFile())
                            }.onFailure { state.message = "无法打开数据目录：${it.message ?: "不支持"}" }
                        }) { Text("打开数据目录", fontSize = 12.sp) }
                    }
                    StatRow("索引与缓存占用", stats?.let { "${fmtBytes(it.first)} · ${it.second} 个文件" } ?: "计算中…")
                    Spacer(Modifier.height(14.dp))
                    OutlinedButton(onClick = { state.rescanAll() }, shape = RoundedCornerShape(10.dp)) {
                        Icon(Icons.Filled.Refresh, null, Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("重新扫描全部根目录")
                    }
                }
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Text("元数据备份", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "导出标签、评分、收藏与智能文件夹为 JSON；换电脑或重建库时可按路径导入恢复。原文件备份仍需你自己完成。",
                        color = Muted, fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onClick = { state.exportMetadata() }, shape = RoundedCornerShape(10.dp)) {
                            Icon(Icons.Filled.Download, null, Modifier.size(15.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("导出元数据 JSON")
                        }
                        OutlinedButton(onClick = { state.importMetadata() }, shape = RoundedCornerShape(10.dp)) {
                            Icon(Icons.Filled.Upload, null, Modifier.size(15.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("导入元数据 JSON")
                        }
                    }
                }
            }
            item { HealthCacheBackupCard(state) }
            item { SettingsGroupLabel("工具") }
            item { FfmpegCard(state) }
            item { SettingsGroupLabel("本地 AI") }
            item { AiSettingsCard(state) }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Text("快捷键", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Spacer(Modifier.height(10.dp))
                    StatRow("Ctrl+K", "命令面板")
                    StatRow("Ctrl+F", "聚焦搜索框")
                    StatRow("? / F1", "快捷键帮助")
                    StatRow("Esc", "关闭详情面板 / 查看器")
                    StatRow("Ctrl+T / Ctrl+W", "新建 / 关闭标签页")
                    StatRow("F", "收藏当前素材")
                    StatRow("1–5 / 0", "评分 / 清除评分")
                    StatRow("Delete", "移入回收站（需确认）")
                    StatRow("Ctrl+Z", "撤销最近操作")
                    StatRow("Ctrl / Shift + 点击", "多选 / 范围选择")
                    StatRow("方向键", "移动焦点（Shift 扩选）")
                    StatRow("空格 / Enter / 双击", "打开查看器或播放器")
                    StatRow("Ctrl+A", "全选当前视图")
                    StatRow("Ctrl+Shift+T", "恢复最近关闭的标签页")
                    StatRow("Ctrl+滚轮", "调节网格密度")
                    StatRow("拖拽素材到侧栏", "打标签 / 归入智能文件夹")
                    StatRow("拖文件夹进窗口", "导入为根目录")
                }
            }
            item { SettingsGroupLabel("关于") }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Text("ReelIsle", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Spacer(Modifier.height(10.dp))
                    // Same version string as the installer file name
                    // (ReelIsle-<version>.exe/.msi) of this build.
                    StatRow("版本", AppVersion.VERSION)
                    Text(
                        "新版安装包可直接覆盖安装升级，无需先卸载；数据目录与库不受影响。",
                        color = Muted, fontSize = 12.sp,
                    )
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, color = Faint, fontSize = 13.sp, modifier = Modifier.width(150.dp))
        Text(value, fontSize = 13.sp, modifier = Modifier.weight(1f))
    }
}

// ---------------------------------------------------------------- AI settings

@Composable
private fun AiSettingsCard(state: AppState) {
    Card(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("本地 AI（分类 / 人脸 / OCR / 语义搜索）", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text(
                    "全部在本机推理，不上传任何图片。模型不随安装包分发，下载到数据目录后才启用；" +
                        "未下载模型时 AI 明确未启用，不会用启发式冒充。分类只作建议，确认前不写正式标签、不移动不删除原文件。",
                    color = Muted, fontSize = 12.sp,
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = state.aiEnabled, onCheckedChange = { state.updateAiEnabled(it) })
        }
        if (!state.aiEnabled) {
            Spacer(Modifier.height(8.dp))
            Text("AI 未启用。开启并下载下方模型后，后台会自动索引新增/变更素材（可暂停）。",
                color = Warning, fontSize = 12.sp)
        }
        Spacer(Modifier.height(12.dp))
        ModelCatalog.packs.forEach { pack ->
            val installed = state.modelInstalled[pack.id] == true
            val downloaded = state.modelDownloadedBytes[pack.id] ?: 0L
            val downloading = state.downloadingPackId == pack.id
            Surface(shape = RoundedCornerShape(10.dp), color = Panel2,
                modifier = Modifier.fillMaxWidth().border(1.dp, Line, RoundedCornerShape(10.dp))) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(pack.title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text(pack.purpose, color = Muted, fontSize = 12.sp)
                        }
                        Text(
                            when {
                                state.verifyingPackId == pack.id -> "校验中…"
                                installed && state.modelVerified[pack.id] == true ->
                                    "已下载 · SHA-256 校验通过"
                                installed && state.modelVerified[pack.id] == false ->
                                    "已下载 · 校验失败待修复"
                                installed -> "已下载（未校验）"
                                downloading -> "下载中"
                                downloaded > 0 -> "已下载 ${fmtBytes(downloaded)}（可续传）"
                                else -> "未下载"
                            },
                            color = when {
                                installed && state.modelVerified[pack.id] == false ->
                                    Warning
                                installed -> BrandBright
                                else -> Faint
                            },
                            fontSize = 12.sp,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text("模型：${pack.modelName}", color = Faint, fontSize = 11.sp)
                    Text("许可：${pack.license} · 大小：${fmtBytes(pack.totalBytes)} · 来源：${pack.sourcePage}",
                        color = Faint, fontSize = 11.sp)
                    pack.files.forEach { f ->
                        Text("${f.fileName} · ${fmtBytes(f.sizeBytes)} · SHA-256 ${f.sha256.take(16)}…",
                            color = Faint, fontSize = 11.sp)
                    }
                    if (downloading) {
                        Spacer(Modifier.height(8.dp))
                        Text(state.downloadLabel ?: "下载中…", color = Muted, fontSize = 12.sp)
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(
                            progress = { state.downloadFraction ?: 0f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text("镜像优先、多源轮换、断点续传；校验 SHA-256 后才启用。",
                            color = Faint, fontSize = 11.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (!installed) {
                            Button(
                                onClick = { state.downloadModel(pack) },
                                enabled = state.downloadingPackId == null,
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Icon(Icons.Filled.Download, null, Modifier.size(15.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (downloaded > 0) "继续下载（续传）" else "下载模型")
                            }
                        } else {
                            OutlinedButton(
                                onClick = { state.verifyModel(pack) },
                                enabled = state.downloadingPackId == null &&
                                    state.verifyingPackId == null,
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(
                                    if (state.verifyingPackId == pack.id) "校验中…"
                                    else "校验并修复",
                                )
                            }
                            OutlinedButton(
                                onClick = { state.deleteModel(pack) },
                                shape = RoundedCornerShape(10.dp),
                            ) { Text("删除模型") }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        Spacer(Modifier.height(6.dp))
        Text("后台索引队列", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        Spacer(Modifier.height(4.dp))
        Text(
            "待处理 ${state.aiQueue.queued} · 进行中 ${state.aiQueue.running} · 已完成 ${state.aiQueue.done}" +
                " · 失败 ${state.aiQueue.failed}" +
                (state.aiCurrentLabel?.let { " · $it" } ?: "") +
                if (state.aiPaused) " · 已暂停" else "",
            color = Muted, fontSize = 12.sp,
        )
        Text(
            "已索引：分类建议 ${state.aiCounts["suggestions"] ?: 0} 条 · 语义向量 ${state.aiCounts["embeddings"] ?: 0} 个" +
                " · 人脸 ${state.aiCounts["faces"] ?: 0} 张 / 人物 ${state.aiCounts["persons"] ?: 0} 组" +
                " · OCR ${state.aiCounts["ocr"] ?: 0} 个。只处理新增/变更素材，断点可续跑。",
            color = Faint, fontSize = 11.sp,
        )
        if (state.aiQueue.pending > 0) {
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = {
                    if (state.aiQueue.total > 0) state.aiQueue.done.toFloat() / state.aiQueue.total else 0f
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { state.enqueueAiNow() }, shape = RoundedCornerShape(10.dp)) {
                Text("立即索引新增/变更")
            }
            OutlinedButton(
                onClick = { state.updateAiPaused(!state.aiPaused) },
                shape = RoundedCornerShape(10.dp),
            ) { Text(if (state.aiPaused) "继续索引" else "暂停索引") }
            if (state.aiQueue.failed > 0) {
                OutlinedButton(onClick = { state.retryFailedAi() }, shape = RoundedCornerShape(10.dp)) {
                    Text("重试失败任务（${state.aiQueue.failed}）")
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        OutlinedButton(onClick = { state.wipeAi() }, shape = RoundedCornerShape(10.dp)) {
            Text("一键关闭并删除 AI 索引与模型", color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(8.dp))
        Text("模型存放在 ${state.modelManager.modelsDir}，可随时删除；删除模型不影响原文件、标签与已确认的分类。",
            color = Faint, fontSize = 11.sp)
    }
}

// ---------------------------------------------------------------- AI review

@Composable
fun AiReviewPage(state: AppState, modifier: Modifier) {
    LaunchedEffect(Unit) { state.refreshAiState() }
    val pendingTotal = state.reviewCategory
        ?.let { state.pendingByCategory[it] ?: 0 }
        ?: state.pendingByCategory.values.sum()
    Column(modifier) {
        PageHeader(
            "AI 分类建议",
            "本地中文 CLIP 的零样本建议，只作参考：接受后才写入正式标签；拒绝后重扫不再建议同一项。" +
                "不移动、不删除原文件。待确认共 $pendingTotal 条" +
                if (pendingTotal > state.pendingSuggestions.size) {
                    "（列表显示前 ${state.pendingSuggestions.size} 条，批量操作处理全部）"
                } else {
                    ""
                } + "。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { state.batchRejectSuggestions() },
                    enabled = pendingTotal > 0,
                    shape = RoundedCornerShape(10.dp),
                ) { Text("批量拒绝（全部 $pendingTotal）") }
                Button(
                    onClick = { state.batchAcceptSuggestions() },
                    enabled = pendingTotal > 0,
                    shape = RoundedCornerShape(10.dp),
                ) { Text("批量接受（全部 $pendingTotal）") }
            }
        }
        if (!state.aiEnabled || state.modelInstalled["clip"] != true) {
            AiNotEnabledHint(state)
            return@Column
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 22.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Pill("全部待确认 ${state.pendingByCategory.values.sum()}", state.reviewCategory == null) {
                state.reviewCategory = null
                state.refreshAiState()
            }
            state.pendingByCategory.entries.sortedByDescending { it.value }.forEach { (cat, count) ->
                Pill("$cat $count", state.reviewCategory == cat) {
                    state.reviewCategory = cat
                    state.refreshAiState()
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        if (state.pendingSuggestions.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("没有待确认的建议", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (state.aiQueue.pending > 0) "AI 索引进行中（待处理 ${state.aiQueue.pending}），完成后建议会出现在这里。"
                        else "新增素材后后台会自动分类；也可以在设置里点「立即索引」。",
                        color = Muted, fontSize = 13.sp,
                    )
                }
            }
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 22.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.pendingSuggestions, key = { "${it.assetId}-${it.category}" }) { suggestion ->
                    val asset = state.pendingSuggestionAssets[suggestion.assetId]
                    Surface(
                        shape = RoundedCornerShape(12.dp), color = Panel,
                        modifier = Modifier.fillMaxWidth().border(1.dp, Line, RoundedCornerShape(12.dp)),
                    ) {
                        Row(
                            Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (asset != null) {
                                var thumb by remember(asset.id, asset.mtimeMs) { mutableStateOf<File?>(null) }
                                LaunchedEffect(asset.id, asset.mtimeMs) {
                                    thumb = withContext(Dispatchers.IO) {
                                        try { state.repo.thumbnailPath(asset, 256)?.toFile() }
                                        catch (e: Exception) { null }
                                    }
                                }
                                Box(
                                    Modifier.size(64.dp).clip(RoundedCornerShape(9.dp)).background(Panel3),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    val file = thumb ?: if (asset.mediaType != "video") File(asset.absolutePath) else null
                                    if (file != null) {
                                        AsyncImage(file, asset.fileName, Modifier.fillMaxSize(),
                                            contentScale = ContentScale.Crop)
                                    }
                                }
                                Spacer(Modifier.width(12.dp))
                            }
                            Column(Modifier.weight(1f)) {
                                Text(asset?.fileName ?: "素材 #${suggestion.assetId}",
                                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    "建议类目「${suggestion.category}」· 置信度 ${(suggestion.confidence * 100).toInt()}%" +
                                        " · 相似度 ${"%.3f".format(suggestion.similarity)} · 来源 ${suggestion.model}（本地）",
                                    color = Muted, fontSize = 12.sp,
                                )
                                if (asset != null && asset.tags.isNotEmpty()) {
                                    Text("现有标签：${asset.tags.joinToString("、")}",
                                        color = Faint, fontSize = 11.sp)
                                }
                            }
                            OutlinedButton(
                                onClick = { state.rejectSuggestion(suggestion) },
                                shape = RoundedCornerShape(9.dp),
                            ) { Text("拒绝") }
                            Spacer(Modifier.width(8.dp))
                            Button(
                                onClick = { state.acceptSuggestion(suggestion) },
                                shape = RoundedCornerShape(9.dp),
                            ) {
                                Icon(Icons.Filled.Check, null, Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("接受并打标签")
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }
}

@Composable
private fun AiNotEnabledHint(state: AppState) {
    Box(Modifier.fillMaxWidth().padding(22.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("本地 AI 未启用", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                "未下载模型前不会做任何 AI 处理，也不会用启发式冒充。请到设置下载模型后开启。",
                color = Muted, fontSize = 13.sp,
            )
            Spacer(Modifier.height(14.dp))
            Button(
                onClick = { state.openPage(Page.Settings, "设置") },
                shape = RoundedCornerShape(10.dp),
            ) { Text("去设置下载模型") }
        }
    }
}

// ---------------------------------------------------------------- people

@Composable
fun PeoplePage(state: AppState, modifier: Modifier) {
    LaunchedEffect(Unit) { state.refreshAiState() }
    var renameTarget by remember { mutableStateOf<dev.reelisle.ai.Person?>(null) }
    var renameText by remember { mutableStateOf("") }
    var mergeFrom by remember { mutableStateOf<dev.reelisle.ai.Person?>(null) }
    val splitChecked = remember { androidx.compose.runtime.mutableStateListOf<Long>() }
    // Split selection belongs to one person only: switching person clears it.
    LaunchedEffect(state.selectedPersonId) { splitChecked.clear() }

    Column(modifier) {
        PageHeader(
            "人物",
            "本地人脸检测 + 特征聚类（YuNet + SFace），不上传。误判可移出（重新检测不会加回），分组可命名、合并、拆分。",
        )
        if (!state.aiEnabled || state.modelInstalled["face"] != true) {
            AiNotEnabledHint(state)
            return@Column
        }
        if (state.persons.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("还没有人物分组", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (state.aiQueue.pending > 0) "人脸索引进行中（待处理 ${state.aiQueue.pending}）…"
                        else "索引完成后，照片里的人会自动聚成组。",
                        color = Muted, fontSize = 13.sp,
                    )
                }
            }
            return@Column
        }
        LazyColumn(
            Modifier.weight(1f).widthIn(max = 920.dp).fillMaxWidth()
                .align(Alignment.CenterHorizontally).padding(horizontal = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                // Person cards: column count adapts to width.
                BoxWithConstraints {
                    val cols = (maxWidth.value / 210).toInt().coerceIn(2, 6)
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        state.persons.chunked(cols).forEach { rowPeople ->
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                rowPeople.forEach { person ->
                                    PersonCard(state, person, Modifier.weight(1f),
                                        onRename = { renameTarget = person; renameText = person.name ?: "" },
                                        onMerge = { mergeFrom = person },
                                    )
                                }
                                repeat(cols - rowPeople.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
            val selected = state.persons.firstOrNull { it.id == state.selectedPersonId }
            if (selected != null) {
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(selected.name ?: "未命名人物", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                Text("${selected.assetCount} 个素材 · ${selected.faceCount} 张人脸 · 来源 YuNet + SFace（本地）",
                                    color = Muted, fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    state.openLibrary(
                                        "人物 · ${selected.name ?: "未命名"}",
                                        personId = selected.id,
                                    )
                                },
                                shape = RoundedCornerShape(9.dp),
                            ) { Text("在素材库查看全部") }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = {
                                    state.splitPersonFaces(
                                        splitChecked.toList(),
                                        expectedPersonId = selected.id,
                                    )
                                    splitChecked.clear()
                                },
                                enabled = splitChecked.isNotEmpty(),
                                shape = RoundedCornerShape(9.dp),
                            ) { Text("勾选拆为新人物（${splitChecked.size}）") }
                        }
                        Spacer(Modifier.height(10.dp))
                        Text("勾选误判/不同的人脸可拆分；「移出」后重新检测不会把该素材加回此人。",
                            color = Faint, fontSize = 11.sp)
                        Spacer(Modifier.height(8.dp))
                        state.personFaces.forEach { face ->
                            val asset = state.personAssets[face.assetId]
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = face.id in splitChecked,
                                    onCheckedChange = { checked ->
                                        if (checked) splitChecked.add(face.id) else splitChecked.remove(face.id)
                                    },
                                )
                                if (asset != null) {
                                    var thumb by remember(asset.id, asset.mtimeMs) { mutableStateOf<File?>(null) }
                                    LaunchedEffect(asset.id, asset.mtimeMs) {
                                        thumb = withContext(Dispatchers.IO) {
                                            try { state.repo.thumbnailPath(asset, 256)?.toFile() }
                                            catch (e: Exception) { null }
                                        }
                                    }
                                    Box(
                                        Modifier.size(52.dp).clip(RoundedCornerShape(8.dp)).background(Panel3),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        val file = thumb ?: if (asset.mediaType != "video") File(asset.absolutePath) else null
                                        if (file != null) {
                                            AsyncImage(file, asset.fileName, Modifier.fillMaxSize(),
                                                contentScale = ContentScale.Crop)
                                        }
                                    }
                                    Spacer(Modifier.width(10.dp))
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(asset?.fileName ?: "素材 #${face.assetId}", fontSize = 13.sp,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("检测置信度 ${(face.score * 100).toInt()}%", color = Faint, fontSize = 11.sp)
                                }
                                TextButton(onClick = { state.removeAssetFromPerson(face.assetId, selected) }) {
                                    Text("移出此人", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    renameTarget?.let { person ->
        DisposableEffect(Unit) {
            state.localModalCount++
            onDispose { state.localModalCount-- }
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("命名人物") },
            text = {
                AutoFocusTextField(
                    state, renameText, { renameText = it },
                    label = "名字", modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(onClick = {
                    state.renamePerson(person, renameText)
                    renameTarget = null
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("取消") }
            },
        )
    }
    mergeFrom?.let { from ->
        DisposableEffect(Unit) {
            state.localModalCount++
            onDispose { state.localModalCount-- }
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { mergeFrom = null },
            title = { Text("合并「${from.name ?: "未命名人物"}」到…") },
            text = {
                Column {
                    state.persons.filter { it.id != from.id }.forEach { target ->
                        TextButton(onClick = {
                            state.mergePerson(target, from)
                            mergeFrom = null
                        }) {
                            Text("${target.name ?: "未命名人物"}（${target.assetCount} 个素材）")
                        }
                    }
                    if (state.persons.size <= 1) {
                        Text("没有其他人物可合并。", color = Muted, fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { mergeFrom = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun PersonCard(
    state: AppState,
    person: dev.reelisle.ai.Person,
    modifier: Modifier,
    onRename: () -> Unit,
    onMerge: () -> Unit,
) {
    val selected = state.selectedPersonId == person.id
    Surface(
        shape = RoundedCornerShape(14.dp), color = Panel,
        modifier = modifier.border(
            if (selected) 2.dp else 1.dp,
            if (selected) BrandBright else Line,
            RoundedCornerShape(14.dp),
        ),
    ) {
        Column(Modifier.padding(12.dp)) {
            val coverId = person.coverAssetId
            var cover by remember(coverId) { mutableStateOf<File?>(null) }
            LaunchedEffect(coverId) {
                cover = withContext(Dispatchers.IO) {
                    try {
                        val asset = coverId?.let { state.repo.asset(it) }
                        asset?.let { (state.repo.thumbnailPath(it, 512) ?: state.repo.previewPath(it))?.toFile() }
                    } catch (e: Exception) { null }
                }
            }
            Box(
                Modifier.fillMaxWidth().height(120.dp).clip(RoundedCornerShape(10.dp)).background(Panel3)
                    .clickable {
                        state.selectedPersonId = if (selected) null else person.id
                        state.refreshAiState()
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (cover != null) {
                    AsyncImage(cover, person.name ?: "人物", Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop)
                } else {
                    Text("👤", fontSize = 34.sp)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(person.name ?: "未命名人物", fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${person.assetCount} 个素材 · ${person.faceCount} 张脸", color = Muted, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                TextButton(onClick = onRename) { Text("命名", fontSize = 12.sp) }
                TextButton(onClick = onMerge) { Text("合并", fontSize = 12.sp) }
                TextButton(onClick = { state.deletePersonGroup(person) }) {
                    Text("删除组", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun CopyButton(text: String, label: String = "复制") {
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    TextButton(onClick = {
        clipboard.setText(androidx.compose.ui.text.AnnotatedString(text))
    }) { Text(label, fontSize = 12.sp) }
}

@Composable
private fun SettingsGroupLabel(text: String) {
    Text(text, color = Faint, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 6.dp))
}

@Composable
private fun HealthCacheBackupCard(state: AppState) {
    Card(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("库健康 · 缓存 · 自动备份", fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { state.loadHealthAndCaches() }, shape = RoundedCornerShape(9.dp)) {
                Text("重新检查", fontSize = 12.sp)
            }
        }
        Spacer(Modifier.height(10.dp))
        val health = state.healthReport
        if (health == null) {
            Text("正在检查库健康…", color = Muted, fontSize = 13.sp)
        } else {
            StatRow("数据库完整性", if (health.integrity == "ok") "正常" else "异常：${health.integrity}")
            StatRow("素材", "正常 ${health.activeCount} · 失效 ${health.missingCount} · 离线根目录 ${health.offlineCount} · 回收站 ${health.trashedCount}")
            StatRow("哈希", "已计算 ${health.hashedCount} · 失败 ${health.hashFailures}")
            StatRow("孤立缩略图", "${health.orphanThumbnails} 个")
            StatRow("数据库占用", fmtBytes(health.dbBytes + health.walBytes))
            StatRow("数据目录可用空间", fmtBytes(health.diskFreeBytes))
            if (health.missingSample.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text("失效文件（前 ${health.missingSample.size} 个）：在侧栏根目录点「重新定位」可指向新位置，标签与相册保留。",
                    color = Warning, fontSize = 12.sp)
                health.missingSample.take(5).forEach { asset ->
                    Text("· ${asset.absolutePath}", color = Muted, fontSize = 11.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Text("缓存（只含可重新生成的数据）", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        val caches = state.cacheStatsState
        if (caches == null) {
            Text("正在统计缓存…", color = Muted, fontSize = 13.sp)
        } else {
            caches.buckets.forEach { bucket ->
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(bucket.label, color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text("${fmtBytes(bucket.bytes)} · ${bucket.files} 个文件", fontSize = 13.sp)
                    Spacer(Modifier.width(10.dp))
                    TextButton(onClick = { state.clearCache(setOf(bucket.kind)) }) { Text("清理") }
                }
            }
            OutlinedButton(
                onClick = { state.clearCache(caches.buckets.map { it.kind }.toSet()) },
                shape = RoundedCornerShape(9.dp),
            ) { Text("清理全部缓存（${fmtBytes(caches.totalBytes)}）") }
            Text("回收站、上传暂存、证书、AI 模型与索引不在缓存清理范围内。",
                color = Faint, fontSize = 11.sp)
        }
        Spacer(Modifier.height(14.dp))
        Text("自动备份与恢复", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        Text(
            "每 24 小时自动备份索引（保留最近 7 份，迁移/恢复前也会备份）。" +
                "备份含设备令牌哈希，请勿分享。恢复在下次启动时校验后替换索引，原文件不受影响。",
            color = Muted, fontSize = 12.sp,
        )
        if (state.pendingRestorePath != null) {
            Spacer(Modifier.height(8.dp))
            Text("已安排恢复：${state.pendingRestorePath}（重启后生效）",
                color = Warning, fontSize = 12.sp)
            TextButton(onClick = { state.cancelStagedRestore() }) { Text("取消恢复") }
        }
        Spacer(Modifier.height(8.dp))
        Button(onClick = { state.createBackupNow() }, shape = RoundedCornerShape(9.dp)) {
            Text("立即备份")
        }
        state.backups.take(7).forEach { backup ->
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(java.io.File(backup.path).name, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${fmtDate(backup.createdAt)} · ${backup.assetCount} 个素材 · ${fmtBytes(backup.bytes)}" +
                            if (backup.valid) " · 校验正常" else " · 校验异常",
                        color = if (backup.valid) Muted else Warning, fontSize = 11.sp,
                    )
                }
                OutlinedButton(
                    onClick = { state.stageRestore(backup) },
                    enabled = backup.valid,
                    shape = RoundedCornerShape(9.dp),
                ) { Text("恢复", fontSize = 12.sp) }
            }
        }
        if (state.backups.isEmpty()) {
            Text("暂无备份，点「立即备份」创建第一份。", color = Muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun FfmpegCard(state: AppState) {
    Card(Modifier.fillMaxWidth()) {
        Text("FFmpeg（视频封面 / 转码 / 特殊格式预览）", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        Spacer(Modifier.height(8.dp))
        if (state.toolStatuses.isEmpty()) {
            Text("正在检测 FFmpeg…", color = Muted, fontSize = 13.sp)
        } else {
            state.toolStatuses.forEach { tool ->
                StatRow(
                    tool.name,
                    if (tool.found) "已找到 · ${tool.source} · ${tool.path}" else "未找到",
                )
                if (tool.version != null) {
                    Text(tool.version, color = Faint, fontSize = 11.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        val missing = state.toolStatuses.any { !it.found }
        if (missing) {
            Spacer(Modifier.height(8.dp))
            Text(
                "未检测到 FFmpeg：视频封面、手机转码与 HEIC/RAW 等预览会受影响；" +
                    "图片浏览与桌面 mpv 播放不受影响。安装包不捆绑 FFmpeg（官方精简构建约 110MB），" +
                    "可在此引导下载到数据目录（断点续传 + SHA-256 校验）。",
                color = Warning, fontSize = 12.sp,
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = { state.downloadFfmpeg() }, shape = RoundedCornerShape(9.dp)) {
                Text(if (missing) "下载 FFmpeg（约 104MB）" else "重新下载 FFmpeg")
            }
            OutlinedButton(onClick = { state.deleteDownloadedFfmpeg() }, shape = RoundedCornerShape(9.dp)) {
                Text("删除已下载工具")
            }
            OutlinedButton(onClick = { state.loadHealthAndCaches() }, shape = RoundedCornerShape(9.dp)) {
                Text("重新检测")
            }
        }
    }
}

// ---------------------------------------------------------------- space

@Composable
fun SpacePage(state: AppState, modifier: Modifier) {
    LaunchedEffect(Unit) { state.loadStorage() }
    Column(modifier) {
        PageHeader("空间分布", "按文件夹、类型、扩展名与月份看占用；点一行跳转到对应素材清理。") {
            OutlinedButton(onClick = { state.loadStorage() }, shape = RoundedCornerShape(10.dp)) {
                Text("刷新")
            }
        }
        val stats = state.storageStats
        if (stats == null) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("正在统计空间…", color = Muted, fontSize = 13.sp)
            }
            return@Column
        }
        LazyColumn(
            Modifier.weight(1f).widthIn(max = 920.dp).fillMaxWidth()
                .align(Alignment.CenterHorizontally).padding(horizontal = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Text("总览", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Spacer(Modifier.height(10.dp))
                    StatRow("素材", "${stats.totalCount} 个 · ${fmtBytes(stats.totalBytes)}")
                    StatRow("精确重复可释放", fmtBytes(stats.reclaimableBytes))
                    StatRow("失效文件", "${stats.missingCount} 个")
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { state.openPage(Page.Duplicates, "重复"); state.loadDuplicates() },
                            shape = RoundedCornerShape(9.dp),
                        ) { Text("去查重清理") }
                        OutlinedButton(
                            onClick = { state.openLibrary("大文件", sort = "size_desc") },
                            shape = RoundedCornerShape(9.dp),
                        ) { Text("查看大文件") }
                    }
                }
            }
            item { SpaceSection(state, "按文件夹", stats.byFolder, stats.totalBytes) { bucket ->
                val root = state.roots.firstOrNull {
                    bucket.key == it.displayName || bucket.key.startsWith(it.displayName + "/")
                }
                val prefix = if (root != null) {
                    bucket.key.removePrefix(root.displayName).trim('/')
                } else ""
                state.openLibrary(
                    "文件夹 · ${bucket.label}",
                    rootId = root?.id,
                    folderPrefix = prefix.takeIf { it.isNotEmpty() && it != "." },
                )
            } }
            item { SpaceSection(state, "按类型", stats.byType, stats.totalBytes) { bucket ->
                state.openLibrary(
                    "类型 · ${bucket.label}",
                    chip = if (bucket.key == "video") "video" else "image",
                )
            } }
            item { SpaceSection(state, "按扩展名", stats.byExt, stats.totalBytes) { bucket ->
                state.tab.query = "ext:${bucket.key}"
                state.openLibrary("扩展名 · ${bucket.label}")
                state.tab.query = "ext:${bucket.key}"
                state.refresh()
            } }
            item { SpaceSection(state, "按月份", stats.byMonth, stats.totalBytes) { bucket ->
                state.openLibrary("月份 · ${bucket.label}")
                state.tab.query = "date:${bucket.key}"
                state.refresh()
            } }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun SpaceSection(
    state: AppState,
    title: String,
    buckets: List<dev.reelisle.model.StorageBucket>,
    totalBytes: Long,
    onClick: (dev.reelisle.model.StorageBucket) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        Spacer(Modifier.height(10.dp))
        if (buckets.isEmpty()) {
            Text("暂无数据", color = Muted, fontSize = 13.sp)
            return@Card
        }
        val maxBytes = buckets.maxOf { it.bytes }.coerceAtLeast(1)
        buckets.take(12).forEach { bucket ->
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                    .clickable { onClick(bucket) }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(bucket.label, fontSize = 13.sp, modifier = Modifier.weight(1f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${bucket.count} 个 · ${fmtBytes(bucket.bytes)}" +
                            if (totalBytes > 0) " · 占总量 ${"%.1f".format(bucket.bytes * 100.0 / totalBytes)}%" else "",
                        color = Muted, fontSize = 12.sp,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("›", color = Faint, fontSize = 14.sp)
                }
                Spacer(Modifier.height(4.dp))
                Box(
                    Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)).background(Panel3),
                ) {
                    Box(
                        Modifier.fillMaxWidth(bucket.bytes.toFloat() / maxBytes)
                            .height(6.dp).clip(RoundedCornerShape(50)).background(BrandBright),
                    )
                }
            }
        }
        if (buckets.size > 12) {
            Text("…共 ${buckets.size} 项，仅显示占用最大的 12 项", color = Faint, fontSize = 11.sp)
        }
    }
}
