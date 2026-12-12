package dev.reelisle.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
                                state.pairingUrl?.let { Text(it, color = Muted, fontSize = 12.sp) }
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
                        Text(cert.fingerprintSha256, fontSize = 12.sp, color = BrandBright)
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
                        TextButton(onClick = {
                            val extra = (state.dupExact + state.dupApprox)
                                .flatMap { group -> group.assets.drop(1).map { it.id } }.toSet()
                            state.dupChecked = extra
                        }) { Text("勾选每组多余副本") }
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
        }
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
                        state.dupChecked = if (checked) state.dupChecked + asset.id else state.dupChecked - asset.id
                    },
                )
                DupThumb(state, asset)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(asset.fileName, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (index == 0) {
                            Spacer(Modifier.width(8.dp))
                            Text("建议保留", color = BrandBright, fontSize = 11.sp,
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
    }
    Column(modifier) {
        PageHeader("设置", "库、缓存与备份。原文件不会被映屿复制或上传。")
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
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
                    StatRow("智能文件夹", "${state.smartFolders.size} 个")
                    StatRow("数据目录", state.repo.dataDir.toString())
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
            item {
                Card(Modifier.fillMaxWidth()) {
                    Text("窗口与托盘", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("关闭窗口时最小化到系统托盘", fontSize = 14.sp)
                            Text(
                                "开启后点关闭只隐藏窗口，局域网服务继续运行（未启动时自动启动），手机仍可访问；" +
                                    "从托盘菜单可重新打开或真正退出。关闭此项则点关闭直接退出应用。",
                                color = Muted, fontSize = 12.sp,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = UiPrefs.closeToTray,
                            onCheckedChange = { UiPrefs.updateCloseToTray(it) },
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Text("网格密度（列宽 ${UiPrefs.densityDp.toInt()}dp，也可 Ctrl+滚轮调节）", fontSize = 14.sp)
                    androidx.compose.material3.Slider(
                        value = UiPrefs.densityDp,
                        onValueChange = { UiPrefs.updateDensity(it) },
                        valueRange = 120f..360f,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Text("快捷键", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Spacer(Modifier.height(10.dp))
                    StatRow("Ctrl+K", "命令面板")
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
