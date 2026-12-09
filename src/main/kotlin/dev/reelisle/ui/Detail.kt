package dev.reelisle.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.input.pointer.pointerInput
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openani.mediamp.compose.MediampPlayerSurface
import org.openani.mediamp.playUri
import org.openani.mediamp.togglePlayWhenReady
import org.openani.mediamp.compose.rememberMediampPlayer
import org.openani.mediamp.features.PlaybackSpeed
import java.io.File

@Composable
fun DetailPanel(state: AppState, asset: Asset) {
    var preview by remember(asset.id, asset.mtimeMs) { mutableStateOf<File?>(null) }
    var meta by remember(asset.id) { mutableStateOf<AssetMeta?>(null) }
    var newTag by remember(asset.id) { mutableStateOf("") }
    LaunchedEffect(asset.id, asset.mtimeMs) {
        val (p, m) = withContext(Dispatchers.IO) {
            val previewFile = try {
                (state.repo.previewPath(asset) ?: state.repo.thumbnailPath(asset, 512))?.toFile()
            } catch (e: Exception) { null }
            val metaValue = try { state.repo.assetMeta(asset.id) } catch (e: Exception) { null }
            previewFile to metaValue
        }
        preview = p; meta = m
    }
    val imageFile = preview ?: if (asset.mediaType != "video") File(asset.absolutePath) else null

    Column(
        Modifier.width(320.dp).fillMaxHeight().background(Panel)
            .verticalScroll(rememberScrollState()).padding(16.dp)
    ) {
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
                    tint = if (star <= asset.rating) Color(0xFFF2C94C) else Faint,
                    modifier = Modifier.size(24.dp).clickable {
                        state.setRating(listOf(asset.id), if (asset.rating == star) 0 else star)
                    },
                )
            }
            Spacer(Modifier.weight(1f))
            Icon(
                if (asset.favorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                "收藏",
                tint = if (asset.favorite) Color(0xFFFF6B81) else Muted,
                modifier = Modifier.size(24.dp).clickable { state.setFavorite(listOf(asset.id), !asset.favorite) },
            )
        }
        Spacer(Modifier.height(12.dp))

        Text("颜色标记", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ColorLabels.forEach { (name, color) ->
                Box(
                    Modifier.size(22.dp).clip(CircleShape).background(color)
                        .border(
                            if (asset.colorLabel == name) 2.dp else 1.dp,
                            if (asset.colorLabel == name) Color.White else Line,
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
        asset.tags.chunked(3).forEach { rowTags ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                rowTags.forEach { tag ->
                    Row(
                        Modifier.clip(RoundedCornerShape(50)).background(Panel3)
                            .padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("#$tag", fontSize = 12.sp, maxLines = 1)
                        Icon(Icons.Filled.Close, "移除标签", tint = Faint,
                            modifier = Modifier.size(13.dp).clickable { state.removeTag(listOf(asset.id), tag) })
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = newTag,
                onValueChange = { newTag = it },
                placeholder = { Text("新标签", fontSize = 12.sp) },
                singleLine = true,
                shape = RoundedCornerShape(9.dp),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = { state.addTag(listOf(asset.id), newTag); newTag = "" }, shape = RoundedCornerShape(9.dp)) {
                Text("添加")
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
        MetaRow("添加日期", fmtDate(asset.addedAt))
        val m = meta
        if (m != null) {
            m.takenAtMs?.let { MetaRow("拍摄时间", fmtDate(it)) }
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
            Text("无可用 EXIF / 媒体元数据", color = Faint, fontSize = 12.sp)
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

// ---------------------------------------------------------------- image viewer

@Composable
fun ImageViewer(state: AppState, asset: Asset) {
    var scale by remember(asset.id) { mutableFloatStateOf(1f) }
    var offset by remember(asset.id) { mutableStateOf(Offset.Zero) }
    var preview by remember(asset.id) { mutableStateOf<File?>(null) }
    LaunchedEffect(asset.id) {
        preview = withContext(Dispatchers.IO) {
            try { state.repo.previewPath(asset)?.toFile() } catch (e: Exception) { null }
        }
    }
    Dialog(
        onDismissRequest = { state.viewerAsset = null },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(color = Color.Black, modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize()) {
                AsyncImage(
                    model = preview ?: File(asset.absolutePath),
                    contentDescription = asset.fileName,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                        .pointerInput(asset.id) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                scale = (scale * zoom).coerceIn(0.5f, 6f)
                                offset += pan
                            }
                        }
                        .graphicsLayer(
                            scaleX = scale, scaleY = scale,
                            translationX = offset.x, translationY = offset.y,
                        ),
                )
                Row(
                    Modifier.align(Alignment.TopCenter).fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(asset.fileName, color = Color.White, fontSize = 14.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    TextButtonLight("−") { scale = (scale / 1.25f).coerceAtLeast(0.5f) }
                    Text("${(scale * 100).toInt()}%", color = Color.White, fontSize = 12.sp)
                    TextButtonLight("+") { scale = (scale * 1.25f).coerceAtMost(6f) }
                    TextButtonLight("重置") { scale = 1f; offset = Offset.Zero }
                    IconButton(onClick = { state.viewerAsset = null }) {
                        Icon(Icons.Filled.Close, "关闭", tint = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
private fun TextButtonLight(text: String, onClick: () -> Unit) {
    Text(text, color = Color.White, fontSize = 14.sp,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp))
}

// ---------------------------------------------------------------- video player

@Composable
fun VideoPlayer(state: AppState, asset: Asset) {
    val player = rememberMediampPlayer()
    val scope = rememberCoroutineScope()
    val playerState by player.state.collectAsState()
    val positionMs by player.currentPositionMillis.collectAsState()
    var speed by remember(asset.id) { mutableFloatStateOf(1f) }
    var scrubbing by remember(asset.id) { mutableStateOf<Float?>(null) }
    val durationMs = (asset.durationMs ?: 0L).coerceAtLeast(1L)

    LaunchedEffect(asset.id) {
        try {
            player.playUri(File(asset.absolutePath).toURI().toString())
        } catch (e: Exception) {
            state.message = "播放失败：${e.message ?: "无法打开视频"}"
        }
    }

    Dialog(
        onDismissRequest = { state.playerAsset = null },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(color = Color.Black, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(asset.fileName, color = Color.White, fontSize = 14.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    IconButton(onClick = { state.playerAsset = null }) {
                        Icon(Icons.Filled.Close, "关闭", tint = Color.White)
                    }
                }
                MediampPlayerSurface(player, Modifier.weight(1f).fillMaxWidth())
                Column(Modifier.fillMaxWidth().background(Color(0xFF0D1417)).padding(horizontal = 18.dp, vertical = 12.dp)) {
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
                            modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                        )
                        Text(fmtDuration(asset.durationMs), color = Muted, fontSize = 12.sp)
                        Spacer(Modifier.width(14.dp))
                        listOf(0.5f, 1f, 1.5f, 2f).forEach { s ->
                            Text(
                                "${s}×",
                                color = if (speed == s) BrandBright else Muted,
                                fontSize = 12.sp,
                                fontWeight = if (speed == s) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        speed = s
                                        player.features[PlaybackSpeed]?.set(s)
                                    }
                                    .padding(horizontal = 7.dp, vertical = 5.dp),
                            )
                        }
                    }
                    if (playerState.isBuffering) {
                        Text("缓冲中…", color = Muted, fontSize = 11.sp)
                    }
                }
            }
        }
    }
}
