package dev.reelisle.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.loadImageBitmap
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import dev.reelisle.model.Asset
import java.awt.image.BufferedImage
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

fun fmtBytes(n: Long): String = when {
    n < 1024 -> "$n B"
    n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
    n < 1024L * 1024 * 1024 -> "%.1f MB".format(n / 1048576.0)
    else -> "%.2f GB".format(n / 1073741824.0)
}

fun fmtDuration(ms: Long?): String {
    if (ms == null || ms <= 0) return ""
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    else "%d:%02d".format(s / 60, s % 60)
}

private val dateFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
fun fmtDate(ms: Long?): String =
    if (ms == null || ms <= 0) "—" else Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(dateFmt)

fun Asset.folderName(): String {
    val parent = File(absolutePath).parentFile
    return parent?.name?.ifBlank { parent.path } ?: "—"
}

fun Asset.aspect(): Float {
    val w = width ?: 0
    val h = height ?: 0
    return if (w > 0 && h > 0) (w.toFloat() / h.toFloat()).coerceIn(0.45f, 2.4f) else 1.25f
}

/** 双帧映屿 brand logo from bundled resources. */
@Composable
fun BrandLogo(sizeDp: Int, modifier: Modifier = Modifier) {
    val bitmap = remember {
        try {
            Thread.currentThread().contextClassLoader.getResourceAsStream("icons/icon-256.png")
                ?.buffered()?.use { loadImageBitmap(it) }
        } catch (e: Throwable) { null }
    }
    if (bitmap != null) {
        Image(bitmap, contentDescription = "ReelIsle",
            modifier = modifier.size(sizeDp.dp).clip(RoundedCornerShape((sizeDp * 0.24f).dp)))
    } else {
        Box(modifier.size(sizeDp.dp).clip(RoundedCornerShape((sizeDp * 0.24f).dp)).background(Brand),
            contentAlignment = androidx.compose.ui.Alignment.Center) {
            Text("R", color = Color.White, fontSize = (sizeDp * 0.5f).sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
fun Pill(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(50))
            .background(if (selected) BrandSoft else Panel2)
            .border(1.dp, if (selected) BrandBright else Line, RoundedCornerShape(50))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(text, color = if (selected) BrandBright else Muted, fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
fun SectionLabel(text: String) {
    Text(text, color = Faint, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 14.dp, top = 16.dp, bottom = 6.dp))
}

/**
 * Blocking choosers; call from IO / a background thread, never
 * composition. On Windows the modern IFileOpenDialog/IFileSaveDialog
 * is used (see WindowsPicker.kt); cancellation returns null without
 * popping a second dialog, while any failure of the modern route —
 * and every non-Windows platform — falls back to JFileChooser.
 */
fun chooseDirectory(title: String): File? {
    if (isWindows()) {
        when (val result = runWindowsPicker(PickerMode.Folder, title)) {
            is PickerResult.Selected -> if (result.file.isDirectory) return result.file
            PickerResult.Cancelled -> return null
            is PickerResult.Failed ->
                System.err.println("ReelIsle modern folder picker: ${result.reason}")
        }
    }
    val chooser = JFileChooser().apply {
        dialogTitle = title
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        isAcceptAllFileFilterUsed = false
    }
    return if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
}

fun chooseOpenFile(title: String, ext: String): File? {
    if (isWindows()) {
        when (val result = runWindowsPicker(PickerMode.OpenFile, title, ext = ext)) {
            is PickerResult.Selected -> if (result.file.isFile) return result.file
            PickerResult.Cancelled -> return null
            is PickerResult.Failed ->
                System.err.println("ReelIsle modern file picker: ${result.reason}")
        }
    }
    val chooser = JFileChooser().apply {
        dialogTitle = title
        fileFilter = FileNameExtensionFilter(ext.uppercase(), ext)
    }
    return if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
}

fun chooseSaveFile(title: String, suggested: String): File? {
    if (isWindows()) {
        val ext = suggested.substringAfterLast('.', "")
        when (val result = runWindowsPicker(
            PickerMode.SaveFile, title, ext = ext.ifEmpty { null }, suggested = suggested,
        )) {
            is PickerResult.Selected -> return result.file
            PickerResult.Cancelled -> return null
            is PickerResult.Failed ->
                System.err.println("ReelIsle modern save picker: ${result.reason}")
        }
    }
    val chooser = JFileChooser().apply {
        dialogTitle = title
        selectedFile = File(suggested)
    }
    return if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
}

fun qrBitmap(content: String, size: Int = 512): ImageBitmap {
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
    val image = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
    for (x in 0 until size) for (y in 0 until size) {
        image.setRGB(x, y, if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
    }
    return image.toComposeImageBitmap()
}
