package dev.reelisle.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import dev.reelisle.model.Asset
import dev.reelisle.model.AssetMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openani.mediamp.compose.MediampPlayerSurface
import org.openani.mediamp.playUri
import org.openani.mediamp.togglePlayWhenReady
import org.openani.mediamp.MediampPlayer
import org.openani.mediamp.features.PlaybackSpeed
import java.io.File

@Composable
fun DetailPanel(state: AppState, asset: Asset) {
    var preview by remember(asset.id, asset.mtimeMs) { mutableStateOf<File?>(null) }
    var meta by remember(asset.id) { mutableStateOf<AssetMeta?>(null) }
    var metaLoaded by remember(asset.id) { mutableStateOf(false) }
    var newTag by remember(asset.id) { mutableStateOf("") }
    var caption by remember(asset.id, asset.caption) { mutableStateOf(asset.caption ?: "") }
    var albumIds by remember(asset.id, state.albums) { mutableStateOf<Set<Long>>(emptySet()) }
    LaunchedEffect(asset.id, state.albums) {
        albumIds = withContext(Dispatchers.IO) {
            try { state.repo.albumIdsForAsset(asset.id).toSet() } catch (e: Exception) { emptySet() }
        }
    }
    LaunchedEffect(asset.id, asset.mtimeMs) {
        val (p, m) = withContext(Dispatchers.IO) {
            val previewFile = try {
                (state.repo.previewPath(asset) ?: state.repo.thumbnailPath(asset, 512))?.toFile()
            } catch (e: Exception) { null }
            val metaValue = try { state.repo.assetMeta(asset.id) } catch (e: Exception) { null }
            previewFile to metaValue
        }
        preview = p; meta = m; metaLoaded = true
    }
    val imageFile = preview ?: if (asset.mediaType != "video") File(asset.absolutePath) else null

    Column(
        Modifier.width(320.dp).fillMaxHeight().background(Panel)
            .verticalScroll(androidx.compose.runtime.key(asset.id) { rememberScrollState() }, reverseScrolling = false).padding(16.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("详情", fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                color = Muted, modifier = Modifier.weight(1f))
            IconButton(onClick = { state.detailDismissedId = asset.id },
                modifier = Modifier.size(32.dp)) {
                Icon(Icons.Filled.Close, "关闭详情面板", tint = Muted, modifier = Modifier.size(18.dp))
            }
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier.fillMaxWidth().aspectRatio(asset.aspect().coerceIn(0.7f, 1.8f))
                .clip(RoundedCornerShape(12.dp)).background(Panel3)
                .clickable { if (asset.mediaType == "video") state.playerAsset = asset else state.viewerAsset = asset },
            contentAlignment = Alignment.Center,
        ) {
            if (imageFile != null) {
                AsyncImage(imageFile, asset.fileName, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Icon(Icons.Filled.Movie, null, tint = Faint, modifier = Modifier.size(40.dp))
            }
            if (asset.mediaType == "video") {
                Box(
                    Modifier.size(52.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.PlayArrow, "播放", tint = Color.White, modifier = Modifier.size(28.dp)) }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(asset.fileName, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(asset.absolutePath, color = Faint, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(14.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            for (star in 1..5) {
                Icon(
                    if (star <= asset.rating) Icons.Filled.Star else Icons.Filled.StarBorder,
                    "评分 $star",
                    tint = if (star <= asset.rating) Warning else Faint,
                    modifier = Modifier.size(24.dp).clickable {
                        state.setRating(listOf(asset.id), if (asset.rating == star) 0 else star)
                    },
                )
            }
            Spacer(Modifier.weight(1f))
            Icon(
                if (asset.favorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                "收藏",
                tint = if (asset.favorite) Color(0xFFE5484D) else Muted,
                modifier = Modifier.size(24.dp).clickable { state.setFavorite(listOf(asset.id), !asset.favorite) },
            )
        }
        Spacer(Modifier.height(12.dp))

        Text(
            "颜色标记" + (asset.colorLabel?.let { " · 当前：${colorLabelName(it)}（再点取消）" } ?: ""),
            color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ColorLabels.forEach { (name, color) ->
                Box(
                    Modifier.size(22.dp).clip(CircleShape).background(color)
                        .border(
                            if (asset.colorLabel == name) 2.dp else 1.dp,
                            if (asset.colorLabel == name) MaterialTheme.colorScheme.onSurface else Line,
                            CircleShape,
                        )
                        .clickable { state.setColor(listOf(asset.id), if (asset.colorLabel == name) null else name) }
                )
            }
        }
        Spacer(Modifier.height(16.dp))

        Text("标签", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        if (asset.tags.isEmpty()) Text("暂无标签", color = Faint, fontSize = 12.sp)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(bottom = 6.dp),
        ) {
            asset.tags.forEach { tag ->
                    Row(
                        Modifier.clip(RoundedCornerShape(50)).background(Panel3)
                            .padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("#$tag", fontSize = 12.sp, maxLines = 1,
                            modifier = Modifier.clickable {
                                state.prompt = PromptReq(
                                    "重命名标签", "新标签名", tag,
                                    hint = "若新名已存在，两个标签会合并；智能文件夹规则同步更新。",
                                ) { name -> if (name.isNotBlank()) state.renameTag(tag, name) }
                            })
                        Icon(Icons.Filled.Close, "移除标签", tint = Faint,
                            modifier = Modifier.size(16.dp).clickable { state.removeTag(listOf(asset.id), tag) })
                    }
            }
        }
        Text("点标签名可重命名（同名自动合并）", color = Faint, fontSize = 11.sp)
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = newTag,
                onValueChange = { newTag = it },
                placeholder = { Text("新标签", fontSize = 12.sp) },
                singleLine = true,
                shape = RoundedCornerShape(9.dp),
                modifier = Modifier.weight(1f).trackTextFocus(state),
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = { state.addTag(listOf(asset.id), newTag); newTag = "" }, enabled = newTag.isNotBlank(), shape = RoundedCornerShape(9.dp)) {
                Text("添加")
            }
        }
        Spacer(Modifier.height(16.dp))
        Text("说明（可搜索）", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = caption,
            onValueChange = { caption = it },
            placeholder = { Text("写一句说明，如：京都岚山清晨", fontSize = 12.sp) },
            shape = RoundedCornerShape(9.dp),
            modifier = Modifier.fillMaxWidth().trackTextFocus(state),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (caption != (asset.caption ?: "")) "说明已修改，未保存" else "只保存在索引里，不改原文件；可撤销。",
                color = if (caption != (asset.caption ?: "")) Warning else Faint, fontSize = 11.sp,
                modifier = Modifier.weight(1f))
            TextButton(
                onClick = { state.setCaption(listOf(asset.id), caption.trim().ifEmpty { null }) },
                enabled = caption != (asset.caption ?: ""),
            ) { Text("保存说明", fontSize = 12.sp) }
        }
        Spacer(Modifier.height(12.dp))
        Text("相册", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        if (state.albums.isEmpty()) {
            Text("暂无相册，在侧栏「相册」新建后可加入。", color = Faint, fontSize = 12.sp)
        } else {
            state.albums.forEach { album ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable {
                        if (album.id in albumIds) state.removeFromAlbum(album.id, listOf(asset.id))
                        else state.addToAlbum(album.id, listOf(asset.id))
                    }.padding(horizontal = 4.dp),
                ) {
                    androidx.compose.material3.Checkbox(
                        checked = album.id in albumIds,
                        onCheckedChange = { checked ->
                            if (checked) state.addToAlbum(album.id, listOf(asset.id))
                            else state.removeFromAlbum(album.id, listOf(asset.id))
                        },
                    )
                    Text(album.name, fontSize = 13.sp, modifier = Modifier.weight(1f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${album.count}", color = Faint, fontSize = 11.sp)
                }
            }
        }
        Spacer(Modifier.height(18.dp))

        // ---- Local AI (suggestions / people / OCR), source + confidence ----
        LaunchedEffect(asset.id, state.aiQueue.done) { state.loadDetailAi(asset.id) }
        Text("本地 AI", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        if (!state.aiEnabled || state.modelInstalled.values.none { it }) {
            Text("AI 未启用（设置中下载模型后开启；未启用时不做任何推测）", color = Faint, fontSize = 12.sp)
        } else if (state.detailAiAssetId != asset.id) {
            Text("加载中…", color = Faint, fontSize = 12.sp)
        } else {
            val suggestions = state.detailSuggestions
            if (suggestions.isEmpty()) {
                Text("暂无分类建议（可能尚未索引）", color = Faint, fontSize = 12.sp)
            }
            suggestions.forEach { suggestion ->
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(vertical = 3.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "「${suggestion.category}」置信度 ${(suggestion.confidence * 100).toInt()}%" +
                                when (suggestion.status) {
                                    "accepted" -> " · 已接受"
                                    "rejected" -> " · 已拒绝"
                                    else -> " · 待确认"
                                },
                            fontSize = 12.sp,
                        )
                        Text("来源 ${suggestion.model} · 相似度 ${"%.3f".format(suggestion.similarity)}",
                            color = Faint, fontSize = 11.sp)
                    }
                    if (suggestion.status == "pending") {
                        TextButton(onClick = { state.rejectSuggestion(suggestion) }) {
                            Text("拒绝", fontSize = 12.sp)
                        }
                        TextButton(onClick = { state.acceptSuggestion(suggestion) }) {
                            Text("接受", fontSize = 12.sp)
                        }
                    }
                }
            }
            if (state.detailPersons.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "人物：" + state.detailPersons.joinToString("、") { it.name ?: "未命名人物" } +
                        "（YuNet + SFace 本地聚类）",
                    fontSize = 12.sp,
                )
                TextButton(onClick = { state.openPage(Page.People, "人物"); state.refreshAiState() }) {
                    Text("在人物页管理", fontSize = 12.sp)
                }
            }
            val ocr = state.detailOcr
            if (ocr != null && ocr.text.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text("OCR 文字（PP-OCRv4 本地 · 置信度 ${(ocr.confidence * 100).toInt()}% · 长卡号/证件号已遮蔽）",
                    color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(ocr.text, fontSize = 12.sp)
            }
        }
        Spacer(Modifier.height(18.dp))

        Text("信息", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        MetaRow("类型", when (asset.mediaType) { "video" -> "视频"; "gif" -> "GIF"; else -> "图片" } + " · ${asset.ext.uppercase()}")
        MetaRow("文件夹", asset.folderName())
        if (asset.width != null && asset.height != null) MetaRow("尺寸", "${asset.width} × ${asset.height}")
        if (asset.durationMs != null) MetaRow("时长", fmtDuration(asset.durationMs))
        MetaRow("大小", fmtBytes(asset.sizeBytes))
        MetaRow("修改日期", fmtDate(asset.mtimeMs))
        MetaRow(
            "拍摄日期",
            fmtDate(asset.takenAtMs ?: asset.mtimeMs) +
                if (asset.takenAtOverrideMs != null) "（已修改 · 只改索引）" else "",
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = {
                val current = java.time.Instant.ofEpochMilli(asset.takenAtMs ?: asset.mtimeMs)
                    .atZone(java.time.ZoneId.systemDefault()).toLocalDateTime()
                state.prompt = PromptReq(
                    "修改拍摄日期", "日期时间（yyyy-MM-dd HH:mm）",
                    current.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")),
                    hint = "只改 ReelIsle 索引并标注，rescan 不丢；不改原文件 EXIF。可撤销。",
                ) { value ->
                    val parsed = runCatching {
                        java.time.LocalDateTime.parse(
                            value.trim(),
                            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
                        ).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                    }.getOrNull()
                    if (parsed != null) state.setTakenAt(listOf(asset.id), parsed)
                    else state.message = "日期格式应为 yyyy-MM-dd HH:mm"
                }
            }) { Text("改拍摄日期", fontSize = 12.sp) }
            TextButton(onClick = { state.shiftTakenAt(listOf(asset.id), 3600_000L) }) {
                Text("+1 小时", fontSize = 12.sp)
            }
            TextButton(onClick = { state.shiftTakenAt(listOf(asset.id), -3600_000L) }) {
                Text("-1 小时", fontSize = 12.sp)
            }
            if (asset.takenAtOverrideMs != null) {
                TextButton(onClick = { state.setTakenAt(listOf(asset.id), null) }) {
                    Text("恢复原始", fontSize = 12.sp)
                }
            }
        }
        MetaRow("添加日期", fmtDate(asset.addedAt))
        val m = meta
        if (m != null) {
            val camera = listOfNotNull(m.cameraMake, m.cameraModel).joinToString(" ").trim()
            if (camera.isNotBlank()) MetaRow("相机", camera)
            m.lens?.let { MetaRow("镜头", it) }
            val exposure = listOfNotNull(m.aperture, m.shutter, m.iso?.let { "ISO $it" }, m.focalLength).joinToString(" · ")
            if (exposure.isNotBlank()) MetaRow("曝光", exposure)
            if (m.hasGps) MetaRow("GPS", "有（坐标默认不展示）")
            m.videoCodec?.let { MetaRow("视频编码", it) }
            m.audioCodec?.let { MetaRow("音频编码", it) }
            m.fps?.let { MetaRow("帧率", "%.1f fps".format(it)) }
            m.bitrate?.let { MetaRow("码率", fmtBytes(it) + "/s") }
        } else {
            Text(if (metaLoaded) "无可用 EXIF / 媒体元数据" else "元数据加载中…",
                color = Faint, fontSize = 12.sp)
        }
        Spacer(Modifier.height(18.dp))

        Button(
            onClick = { if (asset.mediaType == "video") state.playerAsset = asset else state.viewerAsset = asset },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
        ) { Text(if (asset.mediaType == "video") "播放视频" else "查看大图") }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = { state.askDelete(listOf(asset.id)) },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
        ) {
            Icon(Icons.Filled.Delete, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("移入回收站", color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun MetaRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, color = Faint, fontSize = 12.sp, modifier = Modifier.width(76.dp))
        Text(value, fontSize = 12.sp, modifier = Modifier.weight(1f))
    }
}

// ---------------------------------------------------------------- image viewer / player

@Composable
private fun FilmStrip(state: AppState, current: Asset) {
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val index = state.assets.indexOfFirst { it.id == current.id }
    LaunchedEffect(current.id) {
        if (index >= 0) listState.animateScrollToItem(maxOf(0, index - 3))
    }
    androidx.compose.foundation.lazy.LazyRow(
        state = listState,
        modifier = Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.72f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(state.assets, key = { it.id }) { item ->
            var thumb by remember(item.id, item.mtimeMs) { mutableStateOf<File?>(null) }
            LaunchedEffect(item.id, item.mtimeMs) {
                thumb = withContext(Dispatchers.IO) {
                    try { state.repo.thumbnailPath(item, 256)?.toFile() } catch (e: Exception) { null }
                }
            }
            val active = item.id == current.id
            Box(
                Modifier.width(96.dp).height(60.dp).clip(RoundedCornerShape(8.dp))
                    .background(Panel3)
                    .border(if (active) 2.dp else 1.dp, if (active) BrandBright else Line, RoundedCornerShape(8.dp))
                    .clickable { state.openAsset(item) },
                contentAlignment = Alignment.Center,
            ) {
                val file = thumb ?: if (item.mediaType != "video") File(item.absolutePath) else null
                if (file != null) {
                    AsyncImage(file, item.fileName, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                } else {
                    Icon(Icons.Filled.Movie, null, tint = Faint, modifier = Modifier.size(22.dp))
                }
                if (item.mediaType == "video") {
                    Text("▶", color = Color.White, fontSize = 13.sp,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)
                            .clip(RoundedCornerShape(4.dp)).background(Color.Black.copy(alpha = 0.6f))
                            .padding(horizontal = 4.dp, vertical = 1.dp))
                }
            }
        }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun ImageViewer(state: AppState, asset: Asset) {
    var scale by remember(asset.id) { mutableFloatStateOf(1f) }
    var offset by remember(asset.id) { mutableStateOf(Offset.Zero) }
    var preview by remember(asset.id) { mutableStateOf<File?>(null) }
    var viewport by remember { mutableStateOf(androidx.compose.ui.geometry.Size.Zero) }
    val focusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
    // Request focus immediately, not after the preview finishes loading,
    // so Esc/arrow keys work from the first frame.
    LaunchedEffect(Unit) {
        try {
            focusRequester.requestFocus()
        } catch (e: Exception) { /* dialog closing */ }
    }
    LaunchedEffect(asset.id) {
        preview = withContext(Dispatchers.IO) {
            try { state.repo.previewPath(asset)?.toFile() } catch (e: Exception) { null }
        }
    }
    fun clampOffset(o: Offset): Offset {
        // Keep at least a quarter of the image reachable on each axis.
        val maxX = viewport.width * scale * 0.75f
        val maxY = viewport.height * scale * 0.75f
        return Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
    }
    fun zoomAt(cursor: Offset, factor: Float) {
        val newScale = (scale * factor).coerceIn(0.5f, 8f)
        val ratio = newScale / scale
        val center = Offset(viewport.width / 2f, viewport.height / 2f)
        offset = (cursor - center) - (cursor - center - offset) * ratio
        scale = newScale
        if (scale <= 1f) offset = Offset.Zero else offset = clampOffset(offset)
    }
    Dialog(
        onDismissRequest = { state.viewerAsset = null },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(color = Color.Black, modifier = Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize()
                    .focusRequester(focusRequester)
                    .focusable()
                    .onKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                        when (event.key) {
                            Key.Escape -> { state.viewerAsset = null; true }
                            Key.DirectionLeft -> { state.neighborAsset(asset, -1)?.let { state.openAsset(it) }; true }
                            Key.DirectionRight -> { state.neighborAsset(asset, 1)?.let { state.openAsset(it) }; true }
                            else -> false
                        }
                    }
            ) {
                Row(
                    Modifier.fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButtonLight("‹ 上一个", enabled = state.neighborAsset(asset, -1) != null) {
                        state.neighborAsset(asset, -1)?.let { state.openAsset(it) }
                    }
                    Text(
                        "${asset.fileName}  ·  ${state.assets.indexOfFirst { it.id == asset.id } + 1}/${state.assets.size}",
                        color = Color.White, fontSize = 14.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                    TextButtonLight("−") { zoomAt(Offset(viewport.width / 2f, viewport.height / 2f), 1f / 1.25f) }
                    Text(if (scale == 1f) "适配窗口" else "适配 ${(scale * 100).toInt()}%", color = Color.White, fontSize = 12.sp)
                    TextButtonLight("+") { zoomAt(Offset(viewport.width / 2f, viewport.height / 2f), 1.25f) }
                    TextButtonLight("重置") { scale = 1f; offset = Offset.Zero }
                    TextButtonLight("下一个 ›", enabled = state.neighborAsset(asset, 1) != null) {
                        state.neighborAsset(asset, 1)?.let { state.openAsset(it) }
                    }
                    IconButton(onClick = { state.viewerAsset = null }) {
                        Icon(Icons.Filled.Close, "关闭", tint = Color.White)
                    }
                }
                Box(
                    Modifier.weight(1f).fillMaxWidth()
                        .onSizeChanged { viewport = androidx.compose.ui.geometry.Size(it.width.toFloat(), it.height.toFloat()) }
                        .onPointerEvent(PointerEventType.Scroll) { event ->
                            val change = event.changes.firstOrNull() ?: return@onPointerEvent
                            val delta = change.scrollDelta.y
                            if (delta != 0f) {
                                zoomAt(change.position, if (delta < 0) 1.15f else 1f / 1.15f)
                                change.consume()
                            }
                        }
                        .pointerInput(asset.id) {
                            detectTapGestures(onDoubleTap = { pos ->
                                if (scale > 1f) { scale = 1f; offset = Offset.Zero } else zoomAt(pos, 2.5f)
                            })
                        }
                        .pointerInput(asset.id, scale) {
                            if (scale > 1f) {
                                detectDragGestures { change, drag ->
                                    change.consume()
                                    offset = clampOffset(offset + drag)
                                }
                            }
                        }
                ) {
                    AsyncImage(
                        model = preview ?: File(asset.absolutePath),
                        contentDescription = asset.fileName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                            .graphicsLayer(
                                scaleX = scale, scaleY = scale,
                                translationX = offset.x, translationY = offset.y,
                            ),
                    )
                }
                FilmStrip(state, asset)
            }
        }
    }
}

@Composable
private fun TextButtonLight(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        text,
        color = if (enabled) Color.White else Color.White.copy(alpha = 0.35f),
        fontSize = 14.sp,
        modifier = Modifier.clip(RoundedCornerShape(6.dp))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

// ---------------------------------------------------------------- video player

/** Player creation can fail when mpv natives are missing (dev builds);
 *  degrade to a message instead of crashing the whole window. */
@Composable
fun rememberSafeMediampPlayer(): MediampPlayer? {
    val player = remember { try { MediampPlayer(Unit) } catch (e: Throwable) { null } }
    // Release native mpv resources when the viewer/mini/hover leaves
    // composition instead of leaking a player per open.
    DisposableEffect(player) {
        onDispose {
            try {
                (player as? AutoCloseable)?.close()
            } catch (e: Throwable) { /* already released */ }
        }
    }
    return player
}


@Composable
fun VideoPlayer(state: AppState, asset: Asset) {
    val player = rememberSafeMediampPlayer()
    if (player == null) {
        Dialog(onDismissRequest = { state.playerAsset = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(color = Color.Black, modifier = Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().padding(24.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(asset.fileName, color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        TextButtonLight("关闭") { state.playerAsset = null }
                    }
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text("播放器组件不可用（缺少 mpv 原生库），无法播放此视频。",
                            color = Color.White, fontSize = 14.sp)
                    }
                    FilmStrip(state, asset)
                }
            }
        }
        return
    }
    val scope = rememberCoroutineScope()
    val playerState by player.state.collectAsState()
    val positionMs by player.currentPositionMillis.collectAsState()
    // Speed is shared state so viewer <-> mini player stay consistent.
    val speed = state.playbackSpeed
    var scrubbing by remember(asset.id) { mutableStateOf<Float?>(null) }
    var scrubFrame by remember(asset.id) { mutableStateOf<File?>(null) }
    val durationMs = (asset.durationMs ?: 0L).coerceAtLeast(1L)
    val focusRequester = remember { androidx.compose.ui.focus.FocusRequester() }

    LaunchedEffect(Unit) {
        try {
            focusRequester.requestFocus()
        } catch (e: Exception) { /* dialog closing */ }
    }
    LaunchedEffect(asset.id) {
        try {
            player.playUri(File(asset.absolutePath).toURI().toString())
            player.features[PlaybackSpeed]?.set(state.playbackSpeed)
            if (state.playerStartMs > 0) {
                delay(350)
                try { player.seekTo(state.playerStartMs) } catch (e: Exception) { /* ignore */ }
            }
        } catch (e: Exception) {
            state.message = "播放失败：${e.message ?: "无法打开视频"}"
        }
    }
    // Scrub thumbnail: debounce + 2s-bucket frame cache.
    LaunchedEffect(scrubbing) {
        val fraction = scrubbing ?: return@LaunchedEffect
        delay(160)
        val seconds = fraction * durationMs / 1000.0
        scrubFrame = withContext(Dispatchers.IO) {
            try { state.repo.framePath(asset, seconds)?.toFile() } catch (e: Exception) { null }
        }
    }

    Dialog(
        onDismissRequest = { state.playerAsset = null },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(color = Color.Black, modifier = Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize()
                    .focusRequester(focusRequester)
                    .focusable()
                    .onKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                        when (event.key) {
                            Key.Escape -> { state.playerAsset = null; true }
                            Key.Spacebar -> { player.togglePlayWhenReady(); true }
                            Key.DirectionLeft -> {
                                if (event.isShiftPressed) {
                                    state.neighborAsset(asset, -1)?.let { state.openAsset(it) }
                                } else {
                                    scope.launch {
                                        try { player.seekTo((positionMs - 10_000).coerceAtLeast(0)) }
                                        catch (e: Exception) { /* seek unsupported */ }
                                    }
                                }
                                true
                            }
                            Key.DirectionRight -> {
                                if (event.isShiftPressed) {
                                    state.neighborAsset(asset, 1)?.let { state.openAsset(it) }
                                } else {
                                    scope.launch {
                                        try { player.seekTo((positionMs + 10_000).coerceAtMost(durationMs)) }
                                        catch (e: Exception) { /* seek unsupported */ }
                                    }
                                }
                                true
                            }
                            else -> false
                        }
                    }
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButtonLight("‹ 上一个") { state.neighborAsset(asset, -1)?.let { state.openAsset(it) } }
                    Text(asset.fileName, color = Color.White, fontSize = 14.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    TextButtonLight("小窗播放") {
                        state.miniStartMs = positionMs
                        state.miniPlayerAsset = asset
                        state.playerAsset = null
                    }
                    TextButtonLight("下一个 ›") { state.neighborAsset(asset, 1)?.let { state.openAsset(it) } }
                    IconButton(onClick = { state.playerAsset = null }) {
                        Icon(Icons.Filled.Close, "关闭", tint = Color.White)
                    }
                }
                MediampPlayerSurface(player, Modifier.weight(1f).fillMaxWidth())
                Column(Modifier.fillMaxWidth().background(Color(0xFF0D1417)).padding(horizontal = 18.dp, vertical = 12.dp)) {
                    val scrub = scrubbing
                    if (scrub != null) {
                        Row(
                            Modifier.fillMaxWidth().padding(bottom = 6.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val frame = scrubFrame
                            if (frame != null) {
                                AsyncImage(frame, "进度预览",
                                    Modifier.width(160.dp).height(90.dp).clip(RoundedCornerShape(8.dp)),
                                    contentScale = ContentScale.Crop)
                                Spacer(Modifier.width(10.dp))
                            }
                            Text(fmtDuration((scrub * durationMs).toLong()), color = Color.White, fontSize = 14.sp)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { player.togglePlayWhenReady() }) {
                            Icon(
                                if (playerState.playWhenReady) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                if (playerState.playWhenReady) "暂停" else "播放",
                                tint = Color.White, modifier = Modifier.size(30.dp),
                            )
                        }
                        Text(fmtDuration(positionMs), color = Color.White, fontSize = 12.sp)
                        Slider(
                            value = scrubbing ?: (positionMs.toFloat() / durationMs).coerceIn(0f, 1f),
                            onValueChange = { scrubbing = it },
                            onValueChangeFinished = {
                                val target = ((scrubbing ?: 0f) * durationMs).toLong()
                                scrubbing = null
                                scope.launch { try { player.seekTo(target) } catch (e: Exception) { /* seek unsupported */ } }
                            },
                            enabled = asset.durationMs != null,
                            colors = androidx.compose.material3.SliderDefaults.colors(
                                thumbColor = Color(0xFFFF8A75),
                                activeTrackColor = Color(0xFFFF8A75),
                                inactiveTrackColor = Color(0xFF453636),
                            ),
                            modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                        )
                        Text(if (asset.durationMs != null) fmtDuration(asset.durationMs) else "--:--",
                            color = Color(0xFFC9B8B4), fontSize = 12.sp)
                        Spacer(Modifier.width(14.dp))
                        listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { s ->
                            Text(
                                "${s}×",
                                color = if (speed == s) Color(0xFFFF8A75) else Color(0xFFC9B8B4),
                                fontSize = 12.sp,
                                fontWeight = if (speed == s) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        state.playbackSpeed = s
                                        player.features[PlaybackSpeed]?.set(s)
                                    }
                                    .padding(horizontal = 7.dp, vertical = 5.dp),
                            )
                        }
                    }
                    if (playerState.isBuffering) {
                        Text("缓冲中…", color = Color(0xFFC9B8B4), fontSize = 11.sp)
                    }
                }
                FilmStrip(state, asset)
            }
        }
    }
}

/** In-app picture-in-picture: small always-on-top-of-content player in the main window corner. */
@Composable
fun MiniPlayer(state: AppState, asset: Asset, modifier: Modifier = Modifier) {
    val player = rememberSafeMediampPlayer()
    if (player == null) {
        // Clear the dead state (it also blocks Ctrl+A) and tell the user.
        LaunchedEffect(asset.id) {
            state.miniPlayerAsset = null
            state.message = "小窗播放不可用（缺少 mpv 原生库）"
        }
        return
    }
    val playerState by player.state.collectAsState()
    val positionMs by player.currentPositionMillis.collectAsState()
    LaunchedEffect(asset.id) {
        try {
            player.playUri(File(asset.absolutePath).toURI().toString())
            player.features[PlaybackSpeed]?.set(state.playbackSpeed)
            if (state.miniStartMs > 0) {
                delay(350)
                try { player.seekTo(state.miniStartMs) } catch (e: Exception) { /* ignore */ }
            }
        } catch (e: Exception) {
            state.message = "小窗播放失败：${e.message ?: "无法打开视频"}"
        }
    }
    // Keep shared speed in sync if it changes while the mini player runs.
    LaunchedEffect(state.playbackSpeed) {
        try {
            player.features[PlaybackSpeed]?.set(state.playbackSpeed)
        } catch (e: Exception) { /* ignore */ }
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color.Black,
        shadowElevation = 12.dp,
        modifier = modifier.width(360.dp).border(1.dp, Line, RoundedCornerShape(14.dp)),
    ) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                MediampPlayerSurface(player, Modifier.fillMaxSize())
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { player.togglePlayWhenReady() }, modifier = Modifier.size(32.dp)) {
                    Icon(
                        if (playerState.playWhenReady) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        if (playerState.playWhenReady) "暂停" else "播放",
                        tint = Color.White, modifier = Modifier.size(20.dp),
                    )
                }
                Text(asset.fileName, color = Color.White, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                TextButtonLight("展开") {
                    // Preserve progress (and shared speed) into the viewer.
                    val resumeMs = positionMs
                    state.miniPlayerAsset = null
                    state.openAsset(asset, startMs = resumeMs)
                }
                IconButton(onClick = { state.miniPlayerAsset = null }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Filled.Close, "关闭小窗", tint = Color.White, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}
