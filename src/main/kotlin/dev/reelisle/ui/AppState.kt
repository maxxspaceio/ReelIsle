package dev.reelisle.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import dev.reelisle.data.LibraryRepository
import dev.reelisle.lan.CertInfo
import dev.reelisle.lan.LanController
import dev.reelisle.lan.CastDevice
import dev.reelisle.lan.TranscodeJob
import dev.reelisle.lan.UploadInbox
import dev.reelisle.model.Asset
import dev.reelisle.model.AssetFilter
import dev.reelisle.model.DeviceInfo
import dev.reelisle.model.DupGroup
import dev.reelisle.model.OperationRecord
import dev.reelisle.model.RootFolder
import dev.reelisle.model.SmartFolder
import dev.reelisle.model.SmartRule
import dev.reelisle.model.TagInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class Page { Library, Lan, Duplicates, Operations, Settings }

class TabState(val id: Long, title: String) {
    var title by mutableStateOf(title)
    var page by mutableStateOf(Page.Library)
    var query by mutableStateOf("")
    var chip by mutableStateOf("all") // all|image|video|favorite|rating4
    var tag by mutableStateOf<String?>(null)
    var rootId by mutableStateOf<Long?>(null)
    var smartId by mutableStateOf<Long?>(null)
    var masonry by mutableStateOf(true)
    var pinned by mutableStateOf(false)
    var selection by mutableStateOf<Set<Long>>(emptySet())
    var focusedId by mutableStateOf<Long?>(null)
    var anchorId: Long? = null
}

data class ConfirmReq(val title: String, val body: String, val confirmLabel: String, val action: () -> Unit)

class AppState(
    val repo: LibraryRepository,
    val lan: LanController,
    val scope: CoroutineScope,
) {
    private var nextTabId = 2L
    val tabs: SnapshotStateList<TabState> = mutableStateListOf(TabState(1L, "全部素材"))
    var activeTabId by mutableStateOf(1L)
    val tab: TabState get() = tabs.firstOrNull { it.id == activeTabId } ?: tabs.first()

    var roots by mutableStateOf<List<RootFolder>>(emptyList())
    var tags by mutableStateOf<List<TagInfo>>(emptyList())
    var smartFolders by mutableStateOf<List<SmartFolder>>(emptyList())
    var devices by mutableStateOf<List<DeviceInfo>>(emptyList())
    var operations by mutableStateOf<List<OperationRecord>>(emptyList())
    var assets by mutableStateOf<List<Asset>>(emptyList())
    var totalCount by mutableStateOf(0)
    var loading by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    var progressLabel by mutableStateOf<String?>(null)
    var progressFraction by mutableStateOf<Float?>(null)

    var confirm by mutableStateOf<ConfirmReq?>(null)
    var showCommandPalette by mutableStateOf(false)
    var viewerAsset by mutableStateOf<Asset?>(null)
    var playerAsset by mutableStateOf<Asset?>(null)
    var miniPlayerAsset by mutableStateOf<Asset?>(null)
    var miniStartMs by mutableStateOf(0L)
    var showBatchTag by mutableStateOf(false)
    var showBatchRename by mutableStateOf(false)
    var showSaveSmart by mutableStateOf(false)

    var dupExact by mutableStateOf<List<DupGroup>>(emptyList())
    var dupApprox by mutableStateOf<List<DupGroup>>(emptyList())
    var dupChecked by mutableStateOf<Set<Long>>(emptySet())
    var dupLoaded by mutableStateOf(false)

    var lanRunning by mutableStateOf(lan.running)
    var lanPort by mutableStateOf(lan.port)
    var lanHttpsPort by mutableStateOf(lan.httpsPort)
    var certInfo by mutableStateOf<CertInfo?>(null)
    var pairingCode by mutableStateOf<String?>(null)
    var pairingUrl by mutableStateOf<String?>(null)
    var transcodeJobs by mutableStateOf<List<TranscodeJob>>(emptyList())
    var castDevices by mutableStateOf<List<CastDevice>>(emptyList())
    var castSearched by mutableStateOf(false)
    var castSearching by mutableStateOf(false)
    var uploadInboxPath by mutableStateOf<String?>(null)
    var uploadInboxCustom by mutableStateOf(false)

    var ctrlDown = false
    var shiftDown = false

    var hoverAsset by mutableStateOf<Asset?>(null)
    var contextAsset by mutableStateOf<Asset?>(null)
    var contextOffset by mutableStateOf(androidx.compose.ui.unit.IntOffset.Zero)
    var gridColumns = 5

    private val closedTabs = ArrayDeque<String>()

    init {
        UiPrefs.load(repo.dataDir)
        restoreSession()
    }

    private fun encodeTab(t: TabState): String {
        fun enc(v: String?) = java.net.URLEncoder.encode(v ?: "", "UTF-8")
        return listOf(
            enc(t.title), t.page.name, enc(t.query), t.chip, enc(t.tag),
            t.rootId?.toString() ?: "", t.smartId?.toString() ?: "",
            t.masonry.toString(), t.pinned.toString(),
        ).joinToString("|")
    }

    private fun decodeTab(line: String): TabState? {
        val parts = line.split("|")
        if (parts.size < 9) return null
        fun dec(v: String) = java.net.URLDecoder.decode(v, "UTF-8").ifBlank { null }
        val t = TabState(nextTabId++, dec(parts[0]) ?: "全部素材")
        t.page = try { Page.valueOf(parts[1]) } catch (e: Exception) { Page.Library }
        t.query = dec(parts[2]) ?: ""
        t.chip = parts[3].ifBlank { "all" }
        t.tag = dec(parts[4])
        t.rootId = parts[5].toLongOrNull()
        t.smartId = parts[6].toLongOrNull()
        t.masonry = parts[7].toBooleanStrictOrNull() ?: true
        t.pinned = parts[8].toBooleanStrictOrNull() ?: false
        return t
    }

    fun saveSession() {
        try {
            UiPrefs.put("sessionTabs", tabs.joinToString("\n") { encodeTab(it) })
            UiPrefs.put("sessionActive", tabs.indexOfFirst { it.id == activeTabId }.coerceAtLeast(0).toString())
            UiPrefs.put("sessionClosed", closedTabs.joinToString("\n"))
        } catch (e: Exception) { /* non-fatal */ }
    }

    private fun restoreSession() {
        try {
            val saved = UiPrefs.get("sessionTabs")?.lines()?.filter { it.isNotBlank() } ?: return
            val restored = saved.mapNotNull { decodeTab(it) }
            if (restored.isEmpty()) return
            tabs.clear()
            tabs.addAll(restored)
            val activeIdx = UiPrefs.get("sessionActive")?.toIntOrNull() ?: 0
            activeTabId = tabs[activeIdx.coerceIn(0, tabs.size - 1)].id
            UiPrefs.get("sessionClosed")?.lines()?.filter { it.isNotBlank() }
                ?.forEach { closedTabs.addLast(it) }
        } catch (e: Exception) { /* keep default tab */ }
    }

    fun togglePinTab(t: TabState) {
        t.pinned = !t.pinned
        saveSession()
    }

    fun restoreClosedTab() {
        val line = closedTabs.removeLastOrNull()
        if (line == null) {
            message = "没有最近关闭的标签页"
            return
        }
        val t = decodeTab(line) ?: return
        tabs.add(t)
        activeTabId = t.id
        saveSession()
        refresh()
    }

    fun moveFocus(delta: Int) {
        if (assets.isEmpty()) return
        val idx = assets.indexOfFirst { it.id == tab.focusedId }
        val next = if (idx < 0) 0 else (idx + delta).coerceIn(0, assets.size - 1)
        val asset = assets[next]
        tab.focusedId = asset.id
        tab.anchorId = asset.id
        if (!shiftDown) tab.selection = setOf(asset.id)
        else tab.selection = tab.selection + asset.id
    }

    fun selectAllInView() {
        tab.selection = assets.map { it.id }.toSet()
        message = "已全选当前视图 ${tab.selection.size} 个素材"
    }

    fun contextIds(asset: Asset): List<Long> =
        if (asset.id in tab.selection && tab.selection.size > 1) tab.selection.toList() else listOf(asset.id)

    fun dropOnTag(ids: Collection<Long>, tag: String) {
        if (ids.isEmpty()) return
        io {
            repo.setTags(ids, listOf(tag), emptyList())
            withContext(Dispatchers.Main) { message = "已给 ${ids.size} 个素材打上标签 #$tag（只改索引，不动原文件）" }
            refresh()
        }
    }

    fun dropOnSmartFolder(ids: Collection<Long>, folder: SmartFolder) {
        if (ids.isEmpty()) return
        val rule = try {
            kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                .decodeFromString(SmartRule.serializer(), folder.ruleJson)
        } catch (e: Exception) { SmartRule() }
        val actions = mutableListOf<String>()
        io {
            rule.tag?.let { repo.setTags(ids, listOf(it), emptyList()); actions += "标签 #$it" }
            if (rule.favoriteOnly) { repo.setFavorite(ids, true); actions += "收藏" }
            if (rule.minRating > 0) { repo.setRating(ids, rule.minRating); actions += "${rule.minRating} 星评分" }
            rule.colorLabel?.let { repo.setColorLabel(ids, it); actions += "颜色标记" }
            withContext(Dispatchers.Main) {
                message = when {
                    actions.isEmpty() ->
                        "「${folder.name}」的规则无法靠拖放补齐（类型/搜索词条件），未做任何修改"
                    rule.query.isNotBlank() || rule.mediaType != null ->
                        "已补齐 ${actions.joinToString("、")}；但「${folder.name}」还有类型/搜索词条件，不保证全部进入"
                    else -> "已归入「${folder.name}」：${actions.joinToString("、")}（只改索引）"
                }
            }
            refresh()
        }
    }

    fun importDropped(files: List<File>) {
        if (files.isEmpty()) return
        io {
            val dirs = files.filter { it.isDirectory }
            val mediaFiles = files.filter { it.isFile }
            val existing = repo.roots().map { File(it.absPath).canonicalPath }.toSet()
            var addedRoots = 0
            var scanned = 0
            val targets = LinkedHashSet<File>()
            targets.addAll(dirs)
            // Dropped files: index their parent folder as a root (siblings included).
            mediaFiles.mapNotNull { it.parentFile }.forEach { targets.add(it) }
            for (dir in targets) {
                val canonical = try { dir.canonicalPath } catch (e: Exception) { dir.absolutePath }
                val root = if (canonical in existing) {
                    repo.roots().first { File(it.absPath).canonicalPath == canonical }
                } else {
                    addedRoots++
                    repo.addRoot(dir.toPath())
                }
                repo.scanRoot(root.id)
                scanned++
            }
            withContext(Dispatchers.Main) {
                message = buildString {
                    append("拖放导入完成：")
                    if (dirs.isNotEmpty()) append("${dirs.size} 个文件夹")
                    if (mediaFiles.isNotEmpty()) append("${if (dirs.isNotEmpty()) "、" else ""}${mediaFiles.size} 个文件（按所在文件夹建索引，同目录素材一并收录）")
                    append("；新增根目录 $addedRoots 个，扫描 $scanned 处。原文件未复制。")
                }
            }
            refresh()
        }
    }

    fun revealInExplorer(asset: Asset) {
        val file = File(asset.absolutePath)
        try {
            val os = System.getProperty("os.name").lowercase()
            when {
                os.contains("win") -> ProcessBuilder("explorer.exe", "/select,", file.absolutePath).start()
                os.contains("mac") -> ProcessBuilder("open", "-R", file.absolutePath).start()
                else -> java.awt.Desktop.getDesktop().browseFileDirectory(file)
            }
        } catch (e: Exception) {
            message = "无法在资源管理器中显示：${e.message ?: "不支持"}"
        }
    }

    fun newTab(title: String = "全部素材") {
        val t = TabState(nextTabId++, title)
        tabs.add(t)
        activeTabId = t.id
        saveSession()
        refresh()
    }

    fun closeTab(id: Long) {
        if (tabs.size <= 1) return
        val closing = tabs.firstOrNull { it.id == id } ?: return
        if (closing.pinned) {
            message = "固定标签页不能关闭，先取消固定"
            return
        }
        val idx = tabs.indexOfFirst { it.id == id }
        closedTabs.addLast(encodeTab(closing))
        while (closedTabs.size > 10) closedTabs.removeFirst()
        tabs.removeAll { it.id == id }
        if (activeTabId == id) activeTabId = tabs[(idx - 1).coerceAtLeast(0)].id
        saveSession()
        refresh()
    }

    fun openPage(page: Page, title: String) {
        tab.page = page
        tab.title = title
        saveSession()
        refresh()
    }

    fun openLibrary(title: String, chip: String = "all", tag: String? = null, rootId: Long? = null, smartId: Long? = null) {
        val t = tab
        t.page = Page.Library
        t.title = title
        t.chip = chip
        t.tag = tag
        t.rootId = rootId
        t.smartId = smartId
        t.selection = emptySet()
        t.focusedId = null
        saveSession()
        refresh()
    }

    private fun io(block: suspend () -> Unit) {
        scope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { message = "操作失败：${e.message ?: e.javaClass.simpleName}" }
            }
        }
    }

    /** Reload sidebar data + active tab assets. Safe to call on every repo.version bump. */
    fun refresh() {
        val t = tab
        scope.launch(Dispatchers.IO) {
            try {
                val newRoots = repo.roots()
                val newTags = repo.tags()
                val newSmart = repo.smartFolders()
                val newDevices = repo.devices()
                val newOps = repo.operations(100)
                val count = repo.assetCount()
                val list = loadAssets(t)
                withContext(Dispatchers.Main) {
                    roots = newRoots; tags = newTags; smartFolders = newSmart
                    devices = newDevices; operations = newOps; totalCount = count
                    if (tab.id == t.id) assets = list
                    lanRunning = lan.running; lanPort = lan.port; lanHttpsPort = lan.httpsPort
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { message = "加载失败：${e.message ?: e.javaClass.simpleName}" }
            }
        }
    }

    private fun loadAssets(t: TabState): List<Asset> {
        val smart = t.smartId
        if (smart != null) {
            var list = repo.smartFolderAssets(smart)
            if (t.query.isNotBlank()) {
                val q = t.query.lowercase()
                list = list.filter { it.fileName.lowercase().contains(q) || it.tags.any { tag -> tag.lowercase().contains(q) } }
            }
            return when (t.chip) {
                "image" -> list.filter { it.mediaType == "image" || it.mediaType == "gif" }
                "video" -> list.filter { it.mediaType == "video" }
                "favorite" -> list.filter { it.favorite }
                "rating4" -> list.filter { it.rating >= 4 }
                else -> list
            }
        }
        return repo.assets(
            AssetFilter(
                query = t.query,
                mediaType = when (t.chip) { "image" -> "image"; "video" -> "video"; else -> null },
                favoriteOnly = t.chip == "favorite",
                minRating = if (t.chip == "rating4") 4 else 0,
                tag = t.tag,
                rootId = t.rootId,
            )
        )
    }

    fun addFolder() = io {
        val dir = chooseDirectory("选择要添加的文件夹") ?: return@io
        val root = repo.addRoot(dir.toPath())
        withContext(Dispatchers.Main) { progressLabel = "正在扫描 ${root.displayName}…"; progressFraction = null }
        val report = repo.scanRoot(root.id) { done, total ->
            scope.launch(Dispatchers.Main) {
                progressLabel = "扫描中 $done / $total"
                progressFraction = if (total > 0) done.toFloat() / total else null
            }
        }
        withContext(Dispatchers.Main) {
            progressLabel = null; progressFraction = null
            message = "已添加「${root.displayName}」：新增 ${report.added}，更新 ${report.updated}，跳过 ${report.skipped}"
        }
        refresh()
    }

    fun scanRoot(root: RootFolder) = io {
        withContext(Dispatchers.Main) { progressLabel = "正在扫描 ${root.displayName}…" }
        val report = repo.scanRoot(root.id) { done, total ->
            scope.launch(Dispatchers.Main) {
                progressLabel = "扫描中 $done / $total"
                progressFraction = if (total > 0) done.toFloat() / total else null
            }
        }
        withContext(Dispatchers.Main) {
            progressLabel = null; progressFraction = null
            message = "扫描完成：新增 ${report.added}，更新 ${report.updated}，消失 ${report.missing}"
        }
        refresh()
    }

    fun rescanAll() = io {
        withContext(Dispatchers.Main) { progressLabel = "正在重新扫描全部根目录…" }
        val report = repo.scanAll { done, total ->
            scope.launch(Dispatchers.Main) {
                progressLabel = "扫描中 $done / $total"
                progressFraction = if (total > 0) done.toFloat() / total else null
            }
        }
        withContext(Dispatchers.Main) {
            progressLabel = null; progressFraction = null
            message = "重新扫描完成：新增 ${report.added}，更新 ${report.updated}，消失 ${report.missing}"
        }
        refresh()
    }

    fun togglePinned(root: RootFolder) = io { repo.setRootPinned(root.id, !root.pinned); refresh() }

    fun removeRoot(root: RootFolder) {
        confirm = ConfirmReq(
            "移除根目录",
            "将「${root.displayName}」移出映屿？只删除索引，不删除原文件；其标签等整理数据会一并移除。",
            "移除",
        ) { io { repo.removeRoot(root.id); withContext(Dispatchers.Main) { message = "已移除根目录「${root.displayName}」" }; refresh() } }
    }

    fun setFavorite(ids: Collection<Long>, favorite: Boolean) = io { repo.setFavorite(ids, favorite); refresh() }
    fun setRating(ids: Collection<Long>, rating: Int) = io { repo.setRating(ids, rating); refresh() }
    fun setColor(ids: Collection<Long>, color: String?) = io { repo.setColorLabel(ids, color); refresh() }
    fun addTag(ids: Collection<Long>, tag: String) {
        if (tag.isBlank()) return
        io { repo.setTags(ids, listOf(tag.trim()), emptyList()); refresh() }
    }
    fun removeTag(ids: Collection<Long>, tag: String) = io { repo.setTags(ids, emptyList(), listOf(tag)); refresh() }

    fun askDelete(ids: Collection<Long>, label: String = "") {
        if (ids.isEmpty()) return
        val idSet = ids.toSet()
        confirm = ConfirmReq(
            "删除素材",
            "将 ${idSet.size} 个素材移入回收站？$label 可在操作记录中撤销（回收站被清空后无法恢复）。",
            "移入回收站",
        ) {
            io {
                repo.trashAssets(idSet)
                withContext(Dispatchers.Main) {
                    tab.selection = tab.selection - idSet
                    if (tab.focusedId in idSet) tab.focusedId = null
                    dupChecked = dupChecked - idSet
                    message = "已将 ${idSet.size} 个素材移入回收站"
                }
                refresh()
                if (dupLoaded) loadDuplicates()
            }
        }
    }

    fun batchMove(ids: Collection<Long>) = io {
        val dir = chooseDirectory("选择移动目标文件夹") ?: return@io
        val op = repo.moveAssets(ids, dir.toPath())
        withContext(Dispatchers.Main) { message = op.summary; tab.selection = emptySet() }
        refresh()
    }

    fun batchRename(ids: List<Long>, template: String) = io {
        val byId = assets.associateBy { it.id }
        val names = LinkedHashMap<Long, String>()
        ids.forEachIndexed { i, id ->
            val asset = byId[id] ?: return@forEachIndexed
            val base = asset.fileName.substringBeforeLast('.', asset.fileName)
            val ext = asset.fileName.substringAfterLast('.', "")
            var name = template
                .replace("{name}", base)
                .replace("{n}", (i + 1).toString().padStart(3, '0'))
                .trim()
            if (name.isBlank()) name = base
            if (ext.isNotBlank() && !name.endsWith(".$ext", ignoreCase = true)) name = "$name.$ext"
            names[id] = name
        }
        val op = repo.renameAssets(names)
        withContext(Dispatchers.Main) { message = op.summary; tab.selection = emptySet() }
        refresh()
    }

    fun undo(op: OperationRecord) = io {
        val ok = repo.undoOperation(op.id)
        withContext(Dispatchers.Main) { message = if (ok) "已撤销：${op.summary}" else "撤销失败（文件可能已被外部改动）" }
        refresh()
    }

    fun undoLatest() {
        val op = operations.firstOrNull { it.status == "done" || it.status == "partial" }
        if (op == null) message = "没有可撤销的操作" else undo(op)
    }

    fun saveSmartFolder(name: String) {
        val t = tab
        val rule = SmartRule(
            query = t.query,
            mediaType = when (t.chip) { "image" -> "image"; "video" -> "video"; else -> null },
            favoriteOnly = t.chip == "favorite",
            minRating = if (t.chip == "rating4") 4 else 0,
            tag = t.tag,
        )
        io {
            repo.saveSmartFolder(name.ifBlank { "智能文件夹" }, rule)
            withContext(Dispatchers.Main) { message = "已保存智能文件夹" }
            refresh()
        }
    }

    fun deleteSmartFolder(folder: SmartFolder) = io { repo.deleteSmartFolder(folder.id); refresh() }

    fun exportMetadata() = io {
        val file = chooseSaveFile("导出元数据 JSON", "reelisle-metadata.json") ?: return@io
        val json = repo.exportMetadataJson()
        file.writeText(json)
        withContext(Dispatchers.Main) { message = "元数据已导出到 ${file.name}" }
    }

    fun importMetadata() = io {
        val file = chooseOpenFile("导入元数据 JSON", "json") ?: return@io
        val report = repo.importMetadataJson(file.readText())
        withContext(Dispatchers.Main) {
            message = "导入完成：匹配 ${report.matched}，未匹配 ${report.unmatched}，应用标签 ${report.tagsApplied}"
        }
        refresh()
    }

    fun computeHashesAndLoad() = io {
        withContext(Dispatchers.Main) { progressLabel = "正在计算哈希…"; progressFraction = null }
        repo.computeHashes { done, total ->
            scope.launch(Dispatchers.Main) {
                progressLabel = "计算哈希 $done / $total"
                progressFraction = if (total > 0) done.toFloat() / total else null
            }
        }
        withContext(Dispatchers.Main) { progressLabel = null; progressFraction = null }
        loadDuplicates()
    }

    fun loadDuplicates() = io {
        val exact = repo.duplicateGroups("sha256")
        val approx = repo.duplicateGroups("phash", 5)
        withContext(Dispatchers.Main) {
            dupExact = exact; dupApprox = approx; dupLoaded = true
            message = "精确重复 ${exact.size} 组，近似重复 ${approx.size} 组"
        }
    }

    fun toggleLan() = io {
        if (lan.running) {
            lan.stop()
            withContext(Dispatchers.Main) {
                lanRunning = false; lanHttpsPort = 0; pairingCode = null; pairingUrl = null
                message = "局域网服务已停止"
            }
        } else {
            val port = lan.start()
            val cert = lan.certInfo()
            withContext(Dispatchers.Main) {
                lanRunning = lan.running; lanPort = port; lanHttpsPort = lan.httpsPort
                certInfo = cert
                message = when {
                    !lan.running -> "局域网服务启动失败"
                    lan.httpsPort > 0 -> "局域网服务已启动（HTTPS 端口 ${lan.httpsPort}）"
                    else -> "局域网服务已启动，但 HTTPS 端口被占用，仅 HTTP 可用"
                }
            }
        }
        refresh()
    }

    fun newPairingCode() = io {
        if (!lan.running) lan.start()
        val code = repo.createPairingCode()
        val cert = lan.certInfo()
        // Pairing QR points at the HTTPS entry; HTTP stays as compatibility.
        val base = lan.httpsBaseUrl() ?: lan.httpBaseUrl()
        withContext(Dispatchers.Main) {
            lanRunning = lan.running; lanPort = lan.port; lanHttpsPort = lan.httpsPort
            certInfo = cert
            pairingCode = code
            pairingUrl = base?.let { "$it/?code=$code" }
        }
    }

    fun loadCertInfo() = io {
        val cert = lan.certInfo()
        val inbox = UploadInbox.resolve(repo).toString()
        val custom = UploadInbox.isCustom(repo)
        withContext(Dispatchers.Main) {
            certInfo = cert; lanHttpsPort = lan.httpsPort
            uploadInboxPath = inbox; uploadInboxCustom = custom
        }
    }

    fun refreshTranscodeJobs() {
        transcodeJobs = lan.transcodeJobs()
    }

    fun transcodeControl(job: TranscodeJob, action: String) = io {
        lan.transcodeControl(job.jobId, action)
        withContext(Dispatchers.Main) { refreshTranscodeJobs() }
    }

    fun discoverCast() {
        if (castSearching) return
        castSearching = true
        io {
            val devices = runCatching { lan.discoverCastDevices() }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                castDevices = devices
                castSearched = true
                castSearching = false
                message = if (devices.isEmpty()) {
                    "未发现 DLNA 电视（确认电视与电脑同一局域网且已开启 DLNA/媒体共享）"
                } else {
                    "发现 ${devices.size} 台 DLNA 设备"
                }
            }
        }
    }

    fun chooseUploadInbox() = io {
        val dir = chooseDirectory("选择手机上传导入目录") ?: return@io
        repo.setSetting(UploadInbox.SETTING_KEY, dir.absolutePath)
        UploadInbox.ensureIndexed(repo, dir.toPath())
        val inbox = UploadInbox.resolve(repo).toString()
        withContext(Dispatchers.Main) {
            uploadInboxPath = inbox; uploadInboxCustom = true
            message = "手机上传将保存到 $inbox"
        }
        refresh()
    }

    fun resetUploadInbox() = io {
        repo.setSetting(UploadInbox.SETTING_KEY, null)
        val inbox = UploadInbox.resolve(repo).toString()
        withContext(Dispatchers.Main) {
            uploadInboxPath = inbox; uploadInboxCustom = false
            message = "手机上传恢复默认目录 $inbox"
        }
        refresh()
    }

    fun regenerateCertificate() {
        confirm = ConfirmReq(
            "重新生成证书",
            "新证书会立即生效，已信任旧证书的手机需要重新安装并信任新证书（指纹会变化）。" +
                "已配对设备与权限不受影响，HTTP 兼容入口仍可用。",
            "重新生成",
        ) {
            io {
                val cert = lan.regenerateCertificate()
                withContext(Dispatchers.Main) {
                    certInfo = cert; lanRunning = lan.running
                    lanPort = lan.port; lanHttpsPort = lan.httpsPort
                    pairingCode = null; pairingUrl = null
                    message = if (cert != null) "证书已重新生成，请让手机重新信任" else "证书生成失败"
                }
                refresh()
            }
        }
    }

    fun setDeviceCanDelete(device: DeviceInfo, canDelete: Boolean) = io {
        repo.setDeviceCanDelete(device.id, canDelete); refresh()
    }

    fun setDevicePermissions(
        device: DeviceInfo, canBrowse: Boolean, canDelete: Boolean, canUpload: Boolean,
    ) = io {
        repo.setDevicePermissions(device.id, canBrowse, canDelete, canUpload); refresh()
    }

    fun revokeDevice(device: DeviceInfo) {
        confirm = ConfirmReq("撤销配对", "撤销「${device.name}」后，该手机将立即失去访问权限，需要重新扫码配对。", "撤销") {
            io { repo.revokeDevice(device.id); refresh() }
        }
    }

    fun openAsset(asset: Asset) {
        tab.focusedId = asset.id
        if (asset.mediaType == "video") { viewerAsset = null; playerAsset = asset }
        else { playerAsset = null; viewerAsset = asset }
    }

    /** Adjacent asset in the current view, for viewer/player navigation. */
    fun neighborAsset(current: Asset, delta: Int): Asset? {
        val idx = assets.indexOfFirst { it.id == current.id }
        if (idx < 0) return null
        return assets.getOrNull(idx + delta)
    }

    fun focusedAsset(): Asset? = assets.firstOrNull { it.id == tab.focusedId }
    fun selectedAssets(): List<Asset> = assets.filter { it.id in tab.selection }

    fun cacheStats(): Pair<Long, Long> {
        var bytes = 0L
        var files = 0L
        val dir = repo.dataDir.toFile()
        if (dir.exists()) dir.walkTopDown().forEach { f: File -> if (f.isFile) { bytes += f.length(); files++ } }
        return bytes to files
    }
}
