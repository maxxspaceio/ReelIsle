package dev.reelisle.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import dev.reelisle.ai.AiService
import dev.reelisle.ai.ModelCatalog
import dev.reelisle.ai.ModelManager
import dev.reelisle.ai.ModelPack
import dev.reelisle.ai.OcrRecord
import dev.reelisle.ai.Person
import dev.reelisle.ai.QueueStats
import dev.reelisle.ai.Suggestion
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
import dev.reelisle.model.Album
import dev.reelisle.model.TagGroup
import dev.reelisle.model.SearchSyntax
import dev.reelisle.model.StorageStats
import dev.reelisle.model.HealthReport
import dev.reelisle.model.CacheStats
import dev.reelisle.model.BackupInfo
import dev.reelisle.model.TagInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class Page { Library, Lan, Duplicates, Operations, Settings, AiReview, People, Space }

class TabState(val id: Long, title: String) {
    var title by mutableStateOf(title)
    var page by mutableStateOf(Page.Library)
    var query by mutableStateOf("")
    var chip by mutableStateOf("all") // all|image|video|favorite|rating4
    var tag by mutableStateOf<String?>(null)
    var rootId by mutableStateOf<Long?>(null)
    var smartId by mutableStateOf<Long?>(null)
    var aiCategory by mutableStateOf<String?>(null)
    var personId by mutableStateOf<Long?>(null)
    var albumId by mutableStateOf<Long?>(null)
    var sort by mutableStateOf("added_desc")
    var folderPrefix by mutableStateOf<String?>(null)
    var masonry by mutableStateOf(true)
    var pinned by mutableStateOf(false)
    var selection by mutableStateOf<Set<Long>>(emptySet())
    var focusedId by mutableStateOf<Long?>(null)
    var anchorId: Long? = null
}

data class ConfirmReq(val title: String, val body: String, val confirmLabel: String, val action: () -> Unit)
data class PromptReq(
    val title: String, val label: String, val initial: String = "",
    val hint: String = "", val confirmLabel: String = "保存",
    val allowEmpty: Boolean = false,
    val action: (String) -> Unit,
)

/**
 * Batch-rename naming, shared by the dialog preview and execution so the
 * preview order/numbering always matches what actually happens.
 * [ordered] must be in display (current view) order.
 */
fun batchRenameNames(ordered: List<Asset>, template: String): List<Pair<Asset, String>> =
    ordered.mapIndexed { i, asset ->
        val base = asset.fileName.substringBeforeLast('.', asset.fileName)
        val ext = asset.fileName.substringAfterLast('.', "")
        var name = template
            .replace("{name}", base)
            .replace("{n}", (i + 1).toString().padStart(3, '0'))
            .trim()
        if (name.isBlank()) name = base
        if (ext.isNotBlank() && !name.endsWith(".$ext", ignoreCase = true)) name = "$name.$ext"
        asset to name
    }

/**
 * Duplicate-deletion guard: every group must keep at least one unchecked
 * copy. Overlapping groups (an asset in both an exact and an approx
 * group) are handled jointly: checking is only allowed when every group
 * containing the asset still has an unchecked member afterwards.
 */
fun canCheckDuplicate(assetId: Long, checked: Set<Long>, groups: List<DupGroup>): Boolean {
    val after = checked + assetId
    return groups.none { group ->
        group.assets.any { it.id == assetId } &&
            group.assets.all { it.id in after }
    }
}

/** Drop checks that would leave a group with no keeper (first copy kept). */
fun enforceDuplicateKeepers(checked: Set<Long>, groups: List<DupGroup>): Set<Long> {
    var result = checked
    for (group in groups) {
        if (group.assets.isNotEmpty() && group.assets.all { it.id in result }) {
            // Keep the suggested keeper (first in group); if that is also
            // the only copy of an overlapping group, the loop over that
            // group will uncheck its own first copy as needed.
            result = result - group.assets.first().id
        }
    }
    // One pass may not suffice with overlaps; iterate to a fixed point.
    var changed = true
    while (changed) {
        changed = false
        for (group in groups) {
            if (group.assets.isNotEmpty() && group.assets.all { it.id in result }) {
                result = result - group.assets.first().id
                changed = true
            }
        }
    }
    return result
}

/** Chip filter shared by library/AI-category/person/smart views. */
fun applyChipFilter(list: List<Asset>, chip: String): List<Asset> = when (chip) {
    "image" -> list.filter { it.mediaType == "image" || it.mediaType == "gif" }
    "video" -> list.filter { it.mediaType == "video" }
    "favorite" -> list.filter { it.favorite }
    "rating4" -> list.filter { it.rating >= 4 }
    else -> list
}

fun applyQueryFilter(list: List<Asset>, query: String): List<Asset> {
    if (query.isBlank()) return list
    val q = query.lowercase()
    return list.filter {
        it.fileName.lowercase().contains(q) || it.tags.any { tag -> tag.lowercase().contains(q) }
    }
}

/** In-memory search-syntax match for AI/person/smart scopes. */
fun assetMatchesSyntax(asset: Asset, parsed: dev.reelisle.model.ParsedSearch): Boolean {
    val f = parsed.filter
    if (f.query.isNotBlank()) {
        val q = f.query.lowercase()
        val hit = asset.fileName.lowercase().contains(q) ||
            (asset.caption?.lowercase()?.contains(q) == true) ||
            asset.tags.any { it.lowercase().contains(q) } ||
            asset.relPath.lowercase().contains(q)
        if (!hit) return false
    }
    if (f.mediaType != null && asset.mediaType != f.mediaType &&
        !(f.mediaType == "image" && asset.mediaType == "gif")) return false
    if (f.favoriteOnly && !asset.favorite) return false
    if (asset.rating < f.minRating) return false
    if (f.maxRating != null && asset.rating > f.maxRating) return false
    if (f.tag != null && f.tag !in asset.tags) return false
    if (!asset.tags.containsAll(f.tagsAll)) return false
    if (f.tagsAny.isNotEmpty() && asset.tags.none { it in f.tagsAny }) return false
    if (asset.tags.any { it in f.tagsNone }) return false
    if (f.colorLabel != null && asset.colorLabel != f.colorLabel) return false
    if (f.ext != null && asset.ext != f.ext) return false
    if (f.minSizeBytes != null && asset.sizeBytes < f.minSizeBytes) return false
    if (f.maxSizeBytes != null && asset.sizeBytes > f.maxSizeBytes) return false
    val taken = asset.takenAtMs ?: asset.mtimeMs
    if (f.takenFromMs != null && taken < f.takenFromMs) return false
    if (f.takenToMs != null && taken >= f.takenToMs) return false
    if (f.folderPrefix != null &&
        !asset.relPath.startsWith(f.folderPrefix.trim('/') + "/")) return false
    return true
}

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
    var albums by mutableStateOf<List<Album>>(emptyList())
    var tagGroups by mutableStateOf<List<TagGroup>>(emptyList())
    var storageStats by mutableStateOf<StorageStats?>(null)
    var healthReport by mutableStateOf<HealthReport?>(null)
    var cacheStatsState by mutableStateOf<CacheStats?>(null)
    var backups by mutableStateOf<List<BackupInfo>>(emptyList())
    var pendingRestorePath by mutableStateOf<String?>(null)
    var toolStatuses by mutableStateOf<List<dev.reelisle.core.ToolStatus>>(emptyList())
    var showShortcutHelp by mutableStateOf(false)
    var sidebarCollapsed by mutableStateOf(UiPrefs.sidebarCollapsed)

    fun toggleSidebar() {
        sidebarCollapsed = !sidebarCollapsed
        UiPrefs.updateSidebarCollapsed(sidebarCollapsed)
    }
    var longTaskLabel by mutableStateOf<String?>(null)
    @Volatile var toolDownloadCancelled = false
    var devices by mutableStateOf<List<DeviceInfo>>(emptyList())
    var operations by mutableStateOf<List<OperationRecord>>(emptyList())
    var assets by mutableStateOf<List<Asset>>(emptyList())
    var totalCount by mutableStateOf(0)
    var loading by mutableStateOf(false)
    /** Last refresh failure; shown with retry instead of fake loading. */
    var loadError by mutableStateOf<String?>(null)
    var message by mutableStateOf<String?>(null)
    var progressLabel by mutableStateOf<String?>(null)
    var progressFraction by mutableStateOf<Float?>(null)

    var confirm by mutableStateOf<ConfirmReq?>(null)
    /** Asset whose detail panel the user closed; reopened on selection change. */
    var detailDismissedId by mutableStateOf<Long?>(null)
    var searchFocusNonce by mutableStateOf(0L)
    var prompt by mutableStateOf<PromptReq?>(null)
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
    var dupIgnoredCount by mutableStateOf(0)

    var lanRunning by mutableStateOf(lan.running)
    var lanPort by mutableStateOf(lan.port)
    var lanHttpsPort by mutableStateOf(lan.httpsPort)
    var certInfo by mutableStateOf<CertInfo?>(null)
    var pairingCode by mutableStateOf<String?>(null)
    var pairingUrl by mutableStateOf<String?>(null)
    var pairingExpiresAtMs by mutableStateOf(0L)
    var transcodeJobs by mutableStateOf<List<TranscodeJob>>(emptyList())
    var castDevices by mutableStateOf<List<CastDevice>>(emptyList())
    var castSearched by mutableStateOf(false)
    var castSearching by mutableStateOf(false)
    var uploadInboxPath by mutableStateOf<String?>(null)
    var uploadInboxCustom by mutableStateOf(false)

    // ---- Local AI (models downloaded on demand, inference on-device) ----
    val modelManager = ModelManager(repo.dataDir)
    var aiEnabled by mutableStateOf(false)
    var modelInstalled by mutableStateOf<Map<String, Boolean>>(emptyMap())
    var modelDownloadedBytes by mutableStateOf<Map<String, Long>>(emptyMap())
    val ai = AiService(repo, modelManager)
    var aiQueue by mutableStateOf(QueueStats())
    // Loaded by refreshAiState() in the background; reading ai.paused
    // here would open the AI database during first composition.
    var aiPaused by mutableStateOf(false)
    var aiCurrentLabel by mutableStateOf<String?>(null)
    var aiCounts by mutableStateOf<Map<String, Int>>(emptyMap())
    var pendingByCategory by mutableStateOf<Map<String, Int>>(emptyMap())
    /** Assets shown in each AI-category view (pending+accepted), for sidebar counts. */
    var categoryAssetCounts by mutableStateOf<Map<String, Int>>(emptyMap())
    var persons by mutableStateOf<List<Person>>(emptyList())
    var pendingSuggestions by mutableStateOf<List<Suggestion>>(emptyList())
    var pendingSuggestionAssets by mutableStateOf<Map<Long, Asset>>(emptyMap())
    var reviewCategory by mutableStateOf<String?>(null)
    var selectedPersonId by mutableStateOf<Long?>(null)
    var personFaces by mutableStateOf<List<dev.reelisle.ai.FaceRecord>>(emptyList())
    var personAssets by mutableStateOf<Map<Long, Asset>>(emptyMap())
    var detailAiAssetId by mutableStateOf<Long?>(null)
    var detailSuggestions by mutableStateOf<List<Suggestion>>(emptyList())
    var detailPersons by mutableStateOf<List<Person>>(emptyList())
    var detailOcr by mutableStateOf<OcrRecord?>(null)
    var aiSearchNote by mutableStateOf<String?>(null)
    var downloadingPackId by mutableStateOf<String?>(null)
    var downloadLabel by mutableStateOf<String?>(null)
    var downloadFraction by mutableStateOf<Float?>(null)

    // Modifier state is read from pointer keyboardModifiers at click time
    // (see AssetCard); these are only a fallback mirror updated by key
    // events and cleared when the window loses focus.
    var ctrlDown = false
    var shiftDown = false

    /** True while any text field has focus: global shortcuts must not fire. */
    var textInputFocused by mutableStateOf(false)
    private var textFocusCount = 0

    fun onTextFocusChanged(focused: Boolean) {
        textFocusCount = (textFocusCount + if (focused) 1 else -1).coerceAtLeast(0)
        textInputFocused = textFocusCount > 0
    }
    /** Local dialogs (people rename/merge) register here for shortcut guards. */
    var localModalCount by mutableStateOf(0)

    val modalOpen: Boolean
        get() = confirm != null || prompt != null || showShortcutHelp || showBatchTag || showBatchRename || showSaveSmart ||
            showCommandPalette || viewerAsset != null || playerAsset != null ||
            localModalCount > 0

    var hoverAsset by mutableStateOf<Asset?>(null)
    var contextAsset by mutableStateOf<Asset?>(null)
    var contextOffset by mutableStateOf(androidx.compose.ui.unit.IntOffset.Zero)
    var gridColumns = 5
    /** (asset index, nonce) the grid should scroll to after keyboard focus moves. */
    var gridScrollRequest by mutableStateOf<Pair<Int, Long>?>(null)
    private var gridScrollNonce = 0L

    /** Which tab [assets] currently belongs to; stale lists are not operable. */
    var assetsForTabId by mutableStateOf<Long?>(null)
    val assetsBelongToActiveTab: Boolean get() = assetsForTabId == activeTabId

    /** Shared playback speed + start position (viewer <-> mini player). */
    var playbackSpeed by mutableStateOf(1f)
    var playerStartMs by mutableStateOf(0L)

    /** Explicit SHA-256 verification results per pack id (Settings). */
    var modelVerified by mutableStateOf<Map<String, Boolean>>(emptyMap())
    var verifyingPackId by mutableStateOf<String?>(null)

    // Generation guards against out-of-order async completions.
    private val refreshGeneration = java.util.concurrent.atomic.AtomicLong(0)
    private val aiRefreshGeneration = java.util.concurrent.atomic.AtomicLong(0)
    private val detailGeneration = java.util.concurrent.atomic.AtomicLong(0)
    private val dupGeneration = java.util.concurrent.atomic.AtomicLong(0)

    private val closedTabs = ArrayDeque<String>()

    init {
        UiPrefs.load(repo.dataDir)
        aiEnabled = UiPrefs.get("aiEnabled") == "true"
        restoreSession()
        ai.onStateChanged = {
            scope.launch(Dispatchers.Main) { refreshAiState() }
        }
        if (aiEnabled) {
            io {
                ai.setEnabled(true)
                refreshAiState()
            }
        } else if (ai.storeFileExists) {
            // Populate persons/counts/paused without blocking startup.
            refreshAiState()
        }
    }

    /** Reload AI-derived UI state (queue, counts, persons, suggestions). */
    fun refreshAiState() {
        val gen = aiRefreshGeneration.incrementAndGet()
        val categoryAtStart = reviewCategory
        val personAtStart = selectedPersonId
        scope.launch(Dispatchers.IO) {
            try {
                val queue = ai.queueStats()
                val counts = ai.store.counts()
                val pending = ai.store.pendingCountByCategory()
                val categoryCounts = dev.reelisle.ai.AiCategories.labels.associateWith {
                    ai.store.assetIdsForCategory(it).size
                }
                val people = ai.store.persons()
                val suggestions = ai.store.pendingSuggestions(categoryAtStart)
                val suggAssets = suggestions.map { it.assetId }.distinct()
                    .mapNotNull { id -> repo.asset(id)?.let { id to it } }.toMap()
                val faces = if (personAtStart != null) {
                    ai.store.facesForPerson(personAtStart)
                } else {
                    emptyList()
                }
                val pAssets = faces.map { it.assetId }.distinct()
                    .mapNotNull { id -> repo.asset(id)?.let { id to it } }.toMap()
                withContext(Dispatchers.Main) {
                    // Drop stale completions: a newer refresh, a category
                    // switch or a person switch supersedes this result.
                    if (gen != aiRefreshGeneration.get()) return@withContext
                    aiQueue = queue; aiCounts = counts; pendingByCategory = pending
                    categoryAssetCounts = categoryCounts
                    persons = people
                    if (reviewCategory == categoryAtStart) {
                        pendingSuggestions = suggestions
                        pendingSuggestionAssets = suggAssets
                    }
                    if (selectedPersonId == personAtStart) {
                        personFaces = faces; personAssets = pAssets
                    }
                    aiPaused = ai.paused; aiCurrentLabel = ai.currentLabel
                }
            } catch (e: Exception) {
                // AI state is auxiliary; library UI must keep working.
            }
        }
    }

    private fun encodeTab(t: TabState): String {
        fun enc(v: String?) = java.net.URLEncoder.encode(v ?: "", "UTF-8")
        return listOf(
            enc(t.title), t.page.name, enc(t.query), t.chip, enc(t.tag),
            t.rootId?.toString() ?: "", t.smartId?.toString() ?: "",
            t.masonry.toString(), t.pinned.toString(),
            enc(t.aiCategory), t.personId?.toString() ?: "",
            t.albumId?.toString() ?: "", t.sort, enc(t.folderPrefix),
        ).joinToString("|")
    }

    private fun decodeTab(line: String): TabState? {
        val parts = line.split("|")
        if (parts.size < 9) return null
        fun dec(v: String) = java.net.URLDecoder.decode(v, "UTF-8").ifBlank { null }
        val t = TabState(nextTabId++, dec(parts[0]) ?: "全部素材")
        t.page = try { Page.valueOf(parts[1]) } catch (e: Exception) { Page.Library }
        t.query = dec(parts[2]) ?: ""
        t.chip = parts[3].takeIf { it in setOf("all", "image", "video", "favorite", "rating4") }
            ?: "all"
        t.tag = dec(parts[4])
        t.rootId = parts[5].toLongOrNull()
        t.smartId = parts[6].toLongOrNull()
        t.masonry = parts[7].toBooleanStrictOrNull() ?: true
        t.pinned = parts[8].toBooleanStrictOrNull() ?: false
        if (parts.size > 10) {
            t.aiCategory = dec(parts[9])
            t.personId = parts[10].toLongOrNull()
        }
        if (parts.size > 13) {
            t.albumId = parts[11].toLongOrNull()
            t.sort = parts[12].ifBlank { "added_desc" }
            t.folderPrefix = dec(parts[13])
        }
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
        // Closed tabs restore independently: even when the open-tab session
        // is missing/corrupt, Ctrl+Shift+T must still work.
        try {
            UiPrefs.get("sessionClosed")?.lines()?.filter { it.isNotBlank() }
                ?.forEach { closedTabs.addLast(it) }
            while (closedTabs.size > 10) closedTabs.removeFirst()
        } catch (e: Exception) { /* no closed tabs */ }
        try {
            val saved = UiPrefs.get("sessionTabs")?.lines()?.filter { it.isNotBlank() } ?: return
            val restored = saved.mapNotNull { decodeTab(it) }
            if (restored.isEmpty()) return
            tabs.clear()
            tabs.addAll(restored)
            val activeIdx = UiPrefs.get("sessionActive")?.toIntOrNull() ?: 0
            activeTabId = tabs[activeIdx.coerceIn(0, tabs.size - 1)].id
        } catch (e: Exception) { /* keep default tab */ }
    }

    /**
     * Drop tab references that no longer exist (root/tag/smart folder/
     * person removed, unknown AI category) so a restored tab never shows
     * a silently-empty scoped view. Called with freshly loaded lists.
     */
    private fun validateTabReferences(
        rootIds: Set<Long>,
        tagNames: Set<String>,
        smartIds: Set<Long>,
        personIds: Set<Long>?,
        albumIds: Set<Long> = emptySet(),
    ) {
        var changed = false
        for (t in tabs) {
            if (t.rootId != null && t.rootId !in rootIds) { t.rootId = null; changed = true }
            if (t.tag != null && t.tag !in tagNames) { t.tag = null; changed = true }
            if (t.smartId != null && t.smartId !in smartIds) { t.smartId = null; changed = true }
            if (t.albumId != null && albumIds.isNotEmpty() && t.albumId !in albumIds) {
                t.albumId = null; changed = true
            }
            if (t.aiCategory != null &&
                t.aiCategory !in dev.reelisle.ai.AiCategories.labels
            ) {
                t.aiCategory = null; changed = true
            }
            if (personIds != null && t.personId != null && t.personId !in personIds) {
                t.personId = null; changed = true
            }
            if (t.chip !in setOf("all", "image", "video", "favorite", "rating4")) {
                t.chip = "all"; changed = true
            }
        }
        if (changed) saveSession()
    }

    fun togglePinTab(t: TabState) {
        t.pinned = !t.pinned
        saveSession()
    }

    fun restoreClosedTab() {
        while (true) {
            val line = closedTabs.removeLastOrNull()
            if (line == null) {
                message = "没有最近关闭的标签页"
                return
            }
            val t = decodeTab(line) ?: continue // skip corrupt entries
            tabs.add(t)
            activeTabId = t.id
            // refresh() validates references against fresh lists (validating
            // here against possibly-unloaded lists could clear valid refs).
            saveSession()
            refresh()
            return
        }
    }

    fun moveFocus(delta: Int, extendSelection: Boolean = shiftDown) {
        if (assets.isEmpty() || !assetsBelongToActiveTab) return
        val idx = assets.indexOfFirst { it.id == tab.focusedId }
        val next = if (idx < 0) 0 else (idx + delta).coerceIn(0, assets.size - 1)
        val asset = assets[next]
        tab.focusedId = asset.id
        if (detailDismissedId != asset.id) detailDismissedId = null
        if (!extendSelection) {
            tab.anchorId = asset.id
            tab.selection = setOf(asset.id)
        } else {
            val anchorIdx = assets.indexOfFirst { it.id == tab.anchorId }
            if (anchorIdx >= 0) {
                val range = assets.subList(minOf(anchorIdx, next), maxOf(anchorIdx, next) + 1)
                    .map { it.id }.toSet()
                tab.selection = tab.selection + range
            } else {
                tab.anchorId = asset.id
                tab.selection = tab.selection + asset.id
            }
        }
        // Ask the grid to scroll the newly focused card into view.
        gridScrollRequest = next to (++gridScrollNonce)
    }

    fun selectAllInView() {
        if (!assetsBelongToActiveTab) return
        tab.selection = assets.map { it.id }.toSet()
        message = "已全选当前视图 ${tab.selection.size} 个素材"
    }

    fun clearHover(assetId: Long) {
        if (hoverAsset?.id == assetId) hoverAsset = null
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
        val idList = ids.distinct()
        io {
            // Rule JSON is a v2 envelope; decode through the repository
            // (decoding it as a bare SmartRule silently yields defaults).
            val rule = repo.smartRule(folder.id) ?: SmartRule()
            val assetsById = idList.mapNotNull { repo.asset(it) }.associateBy { it.id }
            val targets = idList.mapNotNull { assetsById[it] }
            if (targets.isEmpty()) {
                withContext(Dispatchers.Main) { message = "拖放的素材已不存在，未做修改" }
                return@io
            }
            // Rating: only ever raise to the rule minimum, never lower a
            // higher existing rating. Colour: never silently overwrite an
            // existing different colour. Type/query conditions cannot be
            // satisfied by editing metadata at all.
            val ratingRaise = if (rule.minRating > 0) {
                targets.filter { it.rating < rule.minRating }.map { it.id }
            } else {
                emptyList()
            }
            val colorTargets = rule.colorLabel?.let { color ->
                targets.filter { it.colorLabel == null }.map { it.id }
            } ?: emptyList()
            val colorConflicts = rule.colorLabel?.let { color ->
                targets.filter { it.colorLabel != null && it.colorLabel != color }
            } ?: emptyList()
            val unsatisfiable = buildList {
                if (rule.query.isNotBlank()) add("搜索词「${rule.query}」")
                if (rule.mediaType != null) {
                    val wrongType = targets.count {
                        when (rule.mediaType) {
                            "image" -> it.mediaType != "image" && it.mediaType != "gif"
                            "video" -> it.mediaType != "video"
                            else -> false
                        }
                    }
                    if (wrongType > 0) add("$wrongType 个素材类型不符")
                }
            }
            val actions = buildList {
                rule.tag?.let { add("标签 #$it") }
                if (rule.favoriteOnly) add("收藏")
                if (ratingRaise.isNotEmpty()) add("${ratingRaise.size} 个提升到 ${rule.minRating} 星")
                if (colorTargets.isNotEmpty()) add("${colorTargets.size} 个颜色标记")
            }
            fun apply(overwriteColor: Boolean) {
                io {
                    rule.tag?.let { repo.setTags(idList, listOf(it), emptyList()) }
                    if (rule.favoriteOnly) repo.setFavorite(idList, true)
                    if (ratingRaise.isNotEmpty()) repo.setRating(ratingRaise, rule.minRating)
                    rule.colorLabel?.let { color ->
                        val colorIds = if (overwriteColor) {
                            targets.filter { it.colorLabel != color }.map { it.id }
                        } else {
                            colorTargets
                        }
                        if (colorIds.isNotEmpty()) repo.setColorLabel(colorIds, color)
                    }
                    val appliedLabels = actions +
                        if (overwriteColor && colorConflicts.isNotEmpty()) {
                            listOf("${colorConflicts.size} 个颜色标记覆盖")
                        } else {
                            emptyList()
                        }
                    withContext(Dispatchers.Main) {
                        message = when {
                            appliedLabels.isEmpty() ->
                                "「${folder.name}」的规则无法靠拖放补齐，未做任何修改"
                            unsatisfiable.isNotEmpty() ->
                                "已补齐可补条件（${appliedLabels.joinToString("、")}）；但仍有" +
                                    unsatisfiable.joinToString("、") + "，不保证全部进入「${folder.name}」"
                            else -> "已归入「${folder.name}」：${appliedLabels.joinToString("、")}（只改索引）"
                        }
                    }
                    refresh()
                }
            }
            val needsConfirm = unsatisfiable.isNotEmpty() || colorConflicts.isNotEmpty()
            if (!needsConfirm) {
                apply(overwriteColor = false)
            } else {
                withContext(Dispatchers.Main) {
                    confirm = ConfirmReq(
                        "拖入智能文件夹「${folder.name}」",
                        buildString {
                            if (actions.isNotEmpty()) {
                                append("将补齐：${actions.joinToString("、")}。")
                            }
                            if (colorConflicts.isNotEmpty()) {
                                append(
                                    "${colorConflicts.size} 个素材已有其他颜色标记，" +
                                        "确认后将覆盖为规则颜色。",
                                )
                            }
                            if (unsatisfiable.isNotEmpty()) {
                                append(
                                    "以下条件无法靠拖放满足：${unsatisfiable.joinToString("、")}，" +
                                        "这些素材可能不会进入该文件夹。",
                                )
                            }
                            append("只改索引，不动原文件。")
                        },
                        "确认归入",
                    ) { apply(overwriteColor = colorConflicts.isNotEmpty()) }
                }
            }
        }
    }

    fun importDropped(files: List<File>, parentScopeConfirmed: Boolean = false) {
        if (files.isEmpty()) return
        val mediaFiles = files.filter { it.isFile }
        if (mediaFiles.isNotEmpty() && !parentScopeConfirmed) {
            // Dropping loose files indexes their whole parent folder(s),
            // including siblings the user did not drop — confirm scope first.
            val parents = mediaFiles.mapNotNull { it.parentFile?.absolutePath }.distinct()
            confirm = ConfirmReq(
                "拖入文件将索引所在文件夹",
                "拖入的 ${mediaFiles.size} 个文件会按所在文件夹建索引，同目录的其他素材也会一并收录：\n" +
                    parents.joinToString("\n") +
                    "\n只建索引、不复制原文件。确认继续？",
                "索引这些文件夹",
            ) { importDropped(files, parentScopeConfirmed = true) }
            return
        }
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

    /** Switch tabs without ever showing/operating on the previous tab's list. */
    fun switchTab(id: Long) {
        if (id == activeTabId) return
        activeTabId = id
        // assets still holds the old tab's list until refresh lands;
        // assetsForTabId mismatch makes it non-operable and hidden.
        saveSession()
        refresh()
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

    fun openLibrary(
        title: String, chip: String = "all", tag: String? = null, rootId: Long? = null,
        smartId: Long? = null, aiCategory: String? = null, personId: Long? = null,
        albumId: Long? = null, sort: String? = null, folderPrefix: String? = null,
        layout: String? = null,
    ) {
        val t = tab
        t.page = Page.Library
        t.title = title
        t.chip = chip
        t.tag = tag
        t.rootId = rootId
        t.smartId = smartId
        t.aiCategory = aiCategory
        t.personId = personId
        t.albumId = albumId
        if (sort != null) t.sort = sort
        t.folderPrefix = folderPrefix
        if (layout != null) t.masonry = layout != "grid"
        t.selection = emptySet()
        t.focusedId = null
        t.anchorId = null
        assetsForTabId = null // previous scope's list is stale from now on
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

    /** Immutable filter snapshot so IO work never reads a mutating tab. */
    private data class TabSnapshot(
        val tabId: Long,
        val query: String,
        val chip: String,
        val tag: String?,
        val rootId: Long?,
        val smartId: Long?,
        val aiCategory: String?,
        val personId: Long?,
        val albumId: Long?,
        val sort: String,
        val folderPrefix: String?,
    ) {
        fun matches(t: TabState): Boolean =
            tabId == t.id && query == t.query && chip == t.chip && tag == t.tag &&
                rootId == t.rootId && smartId == t.smartId &&
                aiCategory == t.aiCategory && personId == t.personId &&
                albumId == t.albumId && sort == t.sort && folderPrefix == t.folderPrefix
    }

    private fun snapshotOf(t: TabState) = TabSnapshot(
        t.id, t.query, t.chip, t.tag, t.rootId, t.smartId, t.aiCategory, t.personId,
        t.albumId, t.sort, t.folderPrefix,
    )

    /**
     * Reload sidebar data + active tab assets. Safe to call on every
     * repo.version bump. Generation-guarded: only the latest refresh may
     * publish, and assets are published only when the tab filter still
     * matches the snapshot they were loaded for. Publishing prunes the
     * selection/focus to assets still visible under the current filter.
     */
    fun refresh() {
        val gen = refreshGeneration.incrementAndGet()
        val snap = snapshotOf(tab)
        loading = true
        scope.launch(Dispatchers.IO) {
            try {
                val newRoots = repo.roots()
                val newTags = repo.tags()
                val newSmart = repo.smartFolders()
                val newAlbums = runCatching { repo.albums() }.getOrDefault(emptyList())
                val newGroups = runCatching { repo.tagGroups() }.getOrDefault(emptyList())
                val newDevices = repo.devices()
                val newOps = repo.operations(100)
                val count = repo.assetCount()
                val installed = ModelCatalog.packs.associate { it.id to modelManager.isInstalled(it) }
                val downloaded = ModelCatalog.packs.associate { it.id to modelManager.downloadedBytes(it) }
                // Don't create/open the AI database on every refresh
                // when AI was never used.
                val personIds = try {
                    if (ai.storeFileExists) {
                        ai.store.persons().map { it.id }.toSet()
                    } else {
                        emptySet()
                    }
                } catch (e: Exception) {
                    null
                }
                val list = loadAssets(snap)
                if (aiEnabled) {
                    try { ai.enqueueMissing() } catch (e: Exception) { /* auxiliary */ }
                }
                withContext(Dispatchers.Main) {
                    if (gen != refreshGeneration.get()) return@withContext
                    roots = newRoots; tags = newTags; smartFolders = newSmart
                    albums = newAlbums; tagGroups = newGroups
                    devices = newDevices; operations = newOps; totalCount = count
                    modelInstalled = installed; modelDownloadedBytes = downloaded
                    modelVerified = modelVerified.filterKeys { installed[it] == true }
                    validateTabReferences(
                        newRoots.map { it.id }.toSet(),
                        newTags.map { it.name }.toSet(),
                        newSmart.map { it.id }.toSet(),
                        personIds,
                        newAlbums.map { it.id }.toSet(),
                    )
                    if (snap.matches(tab)) {
                        assets = list
                        assetsForTabId = snap.tabId
                        // Filter changed => invisible selections are dropped,
                        // so batch actions never hit hidden assets.
                        val visible = list.map { it.id }.toHashSet()
                        if (tab.selection.any { it !in visible }) {
                            tab.selection = tab.selection intersect visible
                        }
                        if (tab.focusedId != null && tab.focusedId !in visible) {
                            tab.focusedId = null
                            tab.anchorId = null
                        }
                        if (hoverAsset != null && hoverAsset!!.id !in visible) hoverAsset = null
                        if (contextAsset != null && contextAsset!!.id !in visible) {
                            contextAsset = null
                        }
                    }
                    lanRunning = lan.running; lanPort = lan.port; lanHttpsPort = lan.httpsPort
                    loading = false; loadError = null
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (gen == refreshGeneration.get()) {
                        loading = false
                        loadError = e.message ?: e.javaClass.simpleName
                        message = "加载失败：$loadError"
                    }
                }
            }
        }
    }

    /** Re-sync LAN status + library after the window is reopened from tray. */
    fun onWindowReopened(notice: String? = null) {
        lanRunning = lan.running
        lanPort = lan.port
        lanHttpsPort = lan.httpsPort
        if (notice != null) message = notice
        refresh()
        refreshAiState()
    }

    private var lastSemanticQuery: String? = null
    private var lastSemanticVersion: Long = -1L
    private var lastSemanticResult: List<Pair<Long, Double>> = emptyList()

    private fun loadAssets(snap: TabSnapshot): List<Asset> {
        val parsed = SearchSyntax.parse(snap.query)
        val syntax = parsed.filter
        val aiCategory = snap.aiCategory
        if (aiCategory != null) {
            val ids = ai.store.assetIdsForCategory(aiCategory)
            val list = ids.mapNotNull { repo.asset(it) }.filter { it.status == "active" }
            return applyChipFilter(list.filter { assetMatchesSyntax(it, parsed) }, snap.chip)
        }
        val personId = snap.personId
        if (personId != null) {
            val ids = ai.store.assetIdsForPerson(personId)
            val list = ids.mapNotNull { repo.asset(it) }.filter { it.status == "active" }
            return applyChipFilter(list.filter { assetMatchesSyntax(it, parsed) }, snap.chip)
        }
        val smart = snap.smartId
        if (smart != null) {
            val list = repo.smartFolderAssets(smart)
            return applyChipFilter(list.filter { assetMatchesSyntax(it, parsed) }, snap.chip)
        }
        val base = repo.assets(
            AssetFilter(
                query = syntax.query,
                mediaType = when (snap.chip) {
                    "image" -> "image"; "video" -> "video"; else -> syntax.mediaType
                },
                favoriteOnly = snap.chip == "favorite" || syntax.favoriteOnly,
                minRating = maxOf(if (snap.chip == "rating4") 4 else 0, syntax.minRating),
                maxRating = syntax.maxRating,
                tag = snap.tag ?: syntax.tag,
                tagsAll = syntax.tagsAll, tagsAny = syntax.tagsAny, tagsNone = syntax.tagsNone,
                rootId = snap.rootId ?: syntax.rootId,
                albumId = snap.albumId ?: syntax.albumId,
                albumName = syntax.albumName,
                colorLabel = syntax.colorLabel,
                ext = syntax.ext,
                minSizeBytes = syntax.minSizeBytes, maxSizeBytes = syntax.maxSizeBytes,
                takenFromMs = syntax.takenFromMs, takenToMs = syntax.takenToMs,
                folderPrefix = snap.folderPrefix ?: syntax.folderPrefix,
                sort = snap.sort,
            ),
        )
        // AI-augmented search: OCR text matches + CLIP semantic matches are
        // appended after exact filename/tag matches, and labelled as such.
        // They obey the same chip/tag/root scope as the base results.
        if (syntax.query.isBlank() || !aiEnabled) {
            scope.launch(Dispatchers.Main) { aiSearchNote = null }
            return base
        }
        val ocrIds = try { ai.ocrSearch(syntax.query) } catch (e: Exception) { emptyList() }
        val semantic = try {
            // Cache invalidates whenever the library version moves (new /
            // changed / deleted assets change the embedding set).
            val version = repo.version.value
            if (lastSemanticQuery == syntax.query && lastSemanticVersion == version) {
                lastSemanticResult
            } else {
                ai.semanticSearch(syntax.query).also {
                    lastSemanticQuery = syntax.query
                    lastSemanticVersion = version
                    lastSemanticResult = it
                }
            }
        } catch (e: Exception) { emptyList() }
        fun inScope(asset: Asset): Boolean {
            if (asset.status != "active") return false
            if (snap.tag != null && snap.tag !in asset.tags) return false
            if (snap.rootId != null && asset.rootId != snap.rootId) return false
            if (!assetMatchesSyntax(asset, parsed.copy(
                    filter = syntax.copy(query = ""),
                ))) return false
            return applyChipFilter(listOf(asset), snap.chip).isNotEmpty()
        }
        val seen = base.map { it.id }.toHashSet()
        val extra = ArrayList<Asset>()
        var ocrAdded = 0
        var semanticAdded = 0
        for (id in ocrIds) {
            if (id in seen) continue
            repo.asset(id)?.takeIf { inScope(it) }?.let {
                extra.add(it); seen.add(id); ocrAdded++
            }
        }
        for ((id, _) in semantic) {
            if (id in seen) continue
            repo.asset(id)?.takeIf { inScope(it) }?.let {
                extra.add(it); seen.add(id); semanticAdded++
            }
        }
        val note = when {
            ocrAdded == 0 && semanticAdded == 0 -> null
            else -> "含 AI 结果：OCR 文字匹配 $ocrAdded 个 · 语义匹配 $semanticAdded 个（本地模型）"
        }
        scope.launch(Dispatchers.Main) {
            // Only the still-current query may set the note.
            if (tab.query == snap.query && tab.id == snap.tabId) aiSearchNote = note
        }
        return base + extra
    }

    fun addFolder() = io {
        val dir = chooseDirectory("选择要添加的文件夹") ?: return@io
        val root = repo.addRoot(dir.toPath())
        withContext(Dispatchers.Main) { progressLabel = "正在扫描 ${root.displayName}…"; progressFraction = null }
        longTaskLabel = "扫描"
        val report = repo.scanRoot(root.id) { done, total ->
            reportProgress("扫描中 $done / $total", done, total)
        }
        withContext(Dispatchers.Main) {
            progressLabel = null; progressFraction = null; longTaskLabel = null
            message = "已添加「${root.displayName}」：新增 ${report.added}，更新 ${report.updated}，跳过 ${report.skipped}"
        }
        refresh()
    }

    fun scanRoot(root: RootFolder) = io {
        withContext(Dispatchers.Main) { progressLabel = "正在扫描 ${root.displayName}…" }
        longTaskLabel = "扫描"
        val report = repo.scanRoot(root.id) { done, total ->
            reportProgress("扫描中 $done / $total", done, total)
        }
        withContext(Dispatchers.Main) {
            progressLabel = null; progressFraction = null; longTaskLabel = null
            message = "扫描完成：新增 ${report.added}，更新 ${report.updated}，消失 ${report.missing}"
        }
        refresh()
    }

    fun rescanAll() = io {
        withContext(Dispatchers.Main) { progressLabel = "正在重新扫描全部根目录…" }
        longTaskLabel = "扫描"
        val report = repo.scanAll { done, total ->
            reportProgress("扫描中 $done / $total", done, total)
        }
        withContext(Dispatchers.Main) {
            progressLabel = null; progressFraction = null; longTaskLabel = null
            message = "重新扫描完成：新增 ${report.added}，更新 ${report.updated}，消失 ${report.missing}"
        }
        refresh()
    }

    fun togglePinned(root: RootFolder) = io { repo.setRootPinned(root.id, !root.pinned); refresh() }

    fun removeRoot(root: RootFolder) {
        confirm = ConfirmReq(
            "移除根目录",
            "将「${root.displayName}」移出 ReelIsle？只删除索引，不删除原文件；其标签等整理数据会一并移除。",
            "移除",
        ) { io { repo.removeRoot(root.id); withContext(Dispatchers.Main) { message = "已移除根目录「${root.displayName}」" }; refresh() } }
    }

    fun setFavorite(ids: Collection<Long>, favorite: Boolean) =
        io { repo.setFavorite(ids, favorite); refresh() }

    fun setRating(ids: Collection<Long>, rating: Int) =
        io { repo.setRating(ids, rating); refresh() }

    fun setColor(ids: Collection<Long>, color: String?) =
        io { repo.setColorLabel(ids, color); refresh() }

    fun addTag(ids: Collection<Long>, tag: String) {
        if (tag.isBlank()) return
        val clean = tag.trim()
        io {
            repo.setTags(ids, listOf(clean), emptyList())
            // Keep AI suggestion state in sync with manual tag edits.
            try { ai.store.syncTagDecision(ids, clean, tagPresent = true) } catch (e: Exception) {}
            refresh()
            refreshAiState()
        }
    }

    fun removeTag(ids: Collection<Long>, tag: String) = io {
        repo.setTags(ids, emptyList(), listOf(tag))
        try { ai.store.syncTagDecision(ids, tag, tagPresent = false) } catch (e: Exception) {}
        refresh()
        refreshAiState()
    }

    /** Clear selection only on the tab the async batch was started from. */
    private fun clearSelectionOf(tabId: Long, ids: Set<Long>? = null) {
        val owner = tabs.firstOrNull { it.id == tabId } ?: return
        owner.selection = if (ids == null) emptySet() else owner.selection - ids
        if (owner.focusedId != null && (ids == null || owner.focusedId in ids)) {
            owner.focusedId = null
            owner.anchorId = null
        }
    }

    fun askDelete(ids: Collection<Long>, label: String = "") {
        if (ids.isEmpty()) return
        val idSet = ids.toSet()
        val ownerTabId = activeTabId
        // Duplicate guard: never delete every copy of a group.
        val groups = dupExact + dupApprox
        if (dupLoaded && groups.any { group ->
                group.assets.isNotEmpty() && group.assets.all { it.id in idSet }
            }
        ) {
            message = "不能删除每组的全部副本：每组至少保留一份"
            return
        }
        confirm = ConfirmReq(
            "删除素材",
            "将 ${idSet.size} 个素材移入回收站？$label 可在操作记录中撤销（回收站被清空后无法恢复）。",
            "移入回收站",
        ) {
            io {
                repo.trashAssets(idSet)
                withContext(Dispatchers.Main) {
                    clearSelectionOf(ownerTabId, idSet)
                    dupChecked = dupChecked - idSet
                    message = "已将 ${idSet.size} 个素材移入回收站"
                }
                refresh()
                if (dupLoaded) loadDuplicates()
            }
        }
    }

    fun batchMove(ids: Collection<Long>) {
        val ownerTabId = activeTabId
        val idList = ids.toList()
        io {
            val dir = chooseDirectory("选择移动目标文件夹") ?: return@io
            val op = repo.moveAssets(idList, dir.toPath())
            withContext(Dispatchers.Main) {
                message = op.summary
                clearSelectionOf(ownerTabId)
            }
            refresh()
        }
    }

    /**
     * [ordered] must be in current-view order (see [selectedAssets]);
     * numbering matches the dialog preview exactly via [batchRenameNames].
     */
    fun batchRename(ordered: List<Asset>, template: String) {
        val ownerTabId = activeTabId
        io {
            val names = LinkedHashMap<Long, String>()
            for ((asset, name) in batchRenameNames(ordered, template)) {
                names[asset.id] = name
            }
            val op = repo.renameAssets(names)
            withContext(Dispatchers.Main) {
                message = op.summary
                clearSelectionOf(ownerTabId)
            }
            refresh()
        }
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

    /**
     * Save the current scope as a smart folder. Returns false (saving
     * nothing) when the current scope cannot be represented by a
     * [SmartRule] — AI category / person / root / another smart folder —
     * instead of silently dropping that part of the scope.
     */
    fun saveSmartFolder(name: String): Boolean {
        val t = tab
        val unsupported = buildList {
            if (t.aiCategory != null) add("AI 类目「${t.aiCategory}」")
            if (t.personId != null) add("人物范围")
            if (t.smartId != null) add("智能文件夹范围")
        }
        if (unsupported.isNotEmpty()) {
            message = "当前范围包含智能文件夹无法保存的条件（${unsupported.joinToString("、")}），" +
                "未保存；请先切换到全部素材再用搜索/筛选保存"
            return false
        }
        val syntax = SearchSyntax.parse(t.query).filter
        val rule = SmartRule(
            query = syntax.query,
            mediaType = when (t.chip) { "image" -> "image"; "video" -> "video"; else -> syntax.mediaType },
            favoriteOnly = t.chip == "favorite" || syntax.favoriteOnly,
            minRating = maxOf(if (t.chip == "rating4") 4 else 0, syntax.minRating),
            maxRating = syntax.maxRating,
            tag = t.tag ?: syntax.tag,
            tagsAll = syntax.tagsAll, tagsAny = syntax.tagsAny, tagsNone = syntax.tagsNone,
            albumId = t.albumId ?: syntax.albumId,
            rootId = t.rootId ?: syntax.rootId,
            colorLabel = syntax.colorLabel,
            ext = syntax.ext,
            minSizeBytes = syntax.minSizeBytes, maxSizeBytes = syntax.maxSizeBytes,
            takenFromMs = syntax.takenFromMs, takenToMs = syntax.takenToMs,
            folderPrefix = t.folderPrefix ?: syntax.folderPrefix,
            sort = t.sort,
            layout = if (t.masonry) "masonry" else "grid",
        )
        io {
            repo.saveSmartFolder(name.ifBlank { "智能文件夹" }, rule)
            withContext(Dispatchers.Main) { message = "已保存视图（智能文件夹）" }
            refresh()
        }
        return true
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
        longTaskLabel = "哈希"
        repo.computeHashes { done, total ->
            reportProgress("计算哈希 $done / $total", done, total)
        }
        withContext(Dispatchers.Main) {
            progressLabel = null; progressFraction = null; longTaskLabel = null
        }
        loadDuplicates()
    }

    fun loadDuplicates() {
        val gen = dupGeneration.incrementAndGet()
        io {
            val exact = repo.duplicateGroups("sha256")
            val approx = repo.duplicateGroups("phash", 5)
            val ignored = repo.ignoredDuplicateKeys().size
            withContext(Dispatchers.Main) {
                if (gen != dupGeneration.get()) return@withContext
                dupExact = exact; dupApprox = approx; dupLoaded = true; dupIgnoredCount = ignored
                // Prune stale checks and re-apply the keep-one-copy rule.
                val known = (exact + approx).flatMap { g -> g.assets.map { it.id } }.toSet()
                dupChecked = enforceDuplicateKeepers(dupChecked intersect known, exact + approx)
                message = "精确重复 ${exact.size} 组，近似重复 ${approx.size} 组"
            }
        }
    }

    /** Toggle a duplicate checkbox, refusing to check a group's last keeper. */
    fun toggleDuplicateChecked(assetId: Long, checked: Boolean) {
        if (!checked) {
            dupChecked = dupChecked - assetId
            return
        }
        if (!canCheckDuplicate(assetId, dupChecked, dupExact + dupApprox)) {
            message = "每组至少保留一份，不能勾选全部副本"
            return
        }
        dupChecked = dupChecked + assetId
    }

    /** Check every group's extra copies (all but the suggested keeper). */
    fun checkExtraDuplicates() {
        val extra = (dupExact + dupApprox)
            .flatMap { group -> group.assets.drop(1).map { it.id } }.toSet()
        dupChecked = enforceDuplicateKeepers(extra, dupExact + dupApprox)
    }

    fun toggleLan() = io {
        if (lan.running) {
            lan.stop()
            withContext(Dispatchers.Main) {
                lanRunning = false; lanHttpsPort = 0; pairingCode = null; pairingUrl = null
                message = "局域网服务已停止"
            }
        } else {
            val port = try {
                lan.start()
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    lanRunning = lan.running; lanPort = lan.port; lanHttpsPort = lan.httpsPort
                    message = "局域网服务启动失败：${e.message ?: e.javaClass.simpleName}" +
                        "（检查端口占用或防火墙后重试）"
                }
                return@io
            }
            val cert = lan.certInfo()
            withContext(Dispatchers.Main) {
                lanRunning = lan.running; lanPort = port; lanHttpsPort = lan.httpsPort
                certInfo = cert
                message = when {
                    !lan.running -> "局域网服务启动失败（检查端口占用或防火墙后重试）"
                    lan.httpsPort > 0 -> "局域网服务已启动（HTTPS 端口 ${lan.httpsPort}）"
                    else -> "局域网服务已启动，但 HTTPS 端口被占用，仅 HTTP 可用"
                }
            }
        }
        refresh()
    }

    fun newPairingCode() = io {
        if (!lan.running) {
            try {
                lan.start()
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    lanRunning = lan.running
                    message = "局域网服务启动失败：${e.message ?: e.javaClass.simpleName}"
                }
                return@io
            }
        }
        val code = repo.createPairingCode()
        val cert = lan.certInfo()
        // Pairing QR points at the HTTPS entry; HTTP stays as compatibility.
        val base = lan.httpsBaseUrl() ?: lan.httpBaseUrl()
        withContext(Dispatchers.Main) {
            lanRunning = lan.running; lanPort = lan.port; lanHttpsPort = lan.httpsPort
            certInfo = cert
            pairingCode = code
            pairingExpiresAtMs = System.currentTimeMillis() + 5 * 60_000L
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

    fun openAsset(asset: Asset, startMs: Long = 0L) {
        tab.focusedId = asset.id
        if (detailDismissedId != asset.id) detailDismissedId = null
        if (asset.mediaType == "video") {
            viewerAsset = null
            playerStartMs = startMs
            playerAsset = asset
        } else {
            playerAsset = null
            viewerAsset = asset
        }
    }

    /** Adjacent asset in the current view, for viewer/player navigation. */
    fun neighborAsset(current: Asset, delta: Int): Asset? {
        val idx = assets.indexOfFirst { it.id == current.id }
        if (idx < 0) return null
        return assets.getOrNull(idx + delta)
    }

    fun focusedAsset(): Asset? =
        if (!assetsBelongToActiveTab) null else assets.firstOrNull { it.id == tab.focusedId }

    /** Selected assets in current-view order (batch rename numbering). */
    fun selectedAssets(): List<Asset> =
        if (!assetsBelongToActiveTab) emptyList()
        else assets.filter { it.id in tab.selection }

    fun updateAiEnabled(enabled: Boolean) {
        aiEnabled = enabled
        UiPrefs.put("aiEnabled", enabled.toString())
        io {
            ai.setEnabled(enabled)
            refreshAiState()
        }
        message = if (enabled) {
            if (modelInstalled.values.any { it }) "本地 AI 已开启，索引将在后台进行"
            else "本地 AI 已开启：请先在下方下载模型，未下载前不会做任何 AI 处理"
        } else "本地 AI 已关闭（模型与索引保留，可在设置中一键删除）"
        refresh()
    }

    fun downloadModel(pack: ModelPack) {
        if (downloadingPackId != null) return
        downloadingPackId = pack.id
        downloadLabel = "正在下载「${pack.title}」模型…"
        downloadFraction = 0f
        io {
            try {
                modelManager.download(pack) { done, total, fileName ->
                    scope.launch(Dispatchers.Main) {
                        downloadLabel = "下载「${pack.title}」$fileName · ${fmtBytes(done)} / ${fmtBytes(total)}"
                        downloadFraction = if (total > 0) done.toFloat() / total else null
                    }
                }
                ai.releaseEngines()
                if (aiEnabled) ai.enqueueMissing(force = true)
                withContext(Dispatchers.Main) {
                    modelVerified = modelVerified + (pack.id to true)
                    message = "「${pack.title}」模型下载完成（已校验 SHA-256），后台索引已排队"
                    if (!aiEnabled) updateAiEnabled(true)
                }
                refreshAiState()
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    message = e.message ?: "模型下载失败，断点已保留，可重试续传"
                }
            } finally {
                withContext(Dispatchers.Main) {
                    downloadingPackId = null; downloadLabel = null; downloadFraction = null
                }
                refresh()
            }
        }
    }

    /**
     * Verify an installed pack's SHA-256 hashes; offer one-click repair
     * (re-download only the broken files) when verification fails.
     */
    fun verifyModel(pack: ModelPack) {
        if (verifyingPackId != null || downloadingPackId != null) return
        verifyingPackId = pack.id
        io {
            try {
                val broken = modelManager.verifyPack(pack)
                withContext(Dispatchers.Main) {
                    modelVerified = modelVerified + (pack.id to broken.isEmpty())
                    if (broken.isEmpty()) {
                        message = "「${pack.title}」模型校验通过（SHA-256 一致）"
                    } else {
                        confirm = ConfirmReq(
                            "模型文件损坏",
                            "「${pack.title}」有 ${broken.size} 个文件校验失败（${broken.joinToString("、")}）。" +
                                "修复将删除损坏文件并重新下载，完好文件保留。",
                            "修复模型",
                        ) { repairModel(pack) }
                    }
                }
            } finally {
                withContext(Dispatchers.Main) { verifyingPackId = null }
            }
        }
    }

    fun repairModel(pack: ModelPack) {
        if (downloadingPackId != null) return
        downloadingPackId = pack.id
        downloadLabel = "正在修复「${pack.title}」模型…"
        downloadFraction = 0f
        io {
            try {
                ai.releaseEngines()
                val repaired = modelManager.repairPack(pack) { done, total, fileName ->
                    scope.launch(Dispatchers.Main) {
                        downloadLabel = "修复「${pack.title}」$fileName · ${fmtBytes(done)} / ${fmtBytes(total)}"
                        downloadFraction = if (total > 0) done.toFloat() / total else null
                    }
                }
                ai.releaseEngines()
                if (aiEnabled) ai.enqueueMissing(force = true)
                withContext(Dispatchers.Main) {
                    modelVerified = modelVerified + (pack.id to true)
                    message = if (repaired.isEmpty()) {
                        "「${pack.title}」模型完好，无需修复"
                    } else {
                        "「${pack.title}」已修复 ${repaired.size} 个文件并通过 SHA-256 校验"
                    }
                }
                refreshAiState()
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    message = e.message ?: "模型修复失败，可重试"
                }
            } finally {
                withContext(Dispatchers.Main) {
                    downloadingPackId = null; downloadLabel = null; downloadFraction = null
                }
                refresh()
            }
        }
    }

    fun deleteModel(pack: ModelPack) {
        confirm = ConfirmReq(
            "删除模型",
            "删除「${pack.title}」模型文件（${fmtBytes(pack.totalBytes)}）？已生成的 AI 索引保留，" +
                "重新下载后可继续使用；不影响原文件与标签。",
            "删除模型",
        ) {
            io {
                ai.releaseEngines()
                modelManager.deletePack(pack)
                withContext(Dispatchers.Main) {
                    modelVerified = modelVerified - pack.id
                    message = "已删除「${pack.title}」模型"
                }
                refreshAiState()
                refresh()
            }
        }
    }

    // ------------------------------------------------------------ AI actions

    fun updateAiPaused(paused: Boolean) {
        ai.setPaused(paused)
        aiPaused = paused
        message = if (paused) "AI 索引已暂停（进度保留，可继续）" else "AI 索引继续"
        refreshAiState()
    }

    fun retryFailedAi() = io {
        ai.retryFailed()
        withContext(Dispatchers.Main) { message = "失败的 AI 任务已重新排队" }
        refreshAiState()
    }

    fun enqueueAiNow() = io {
        if (!aiEnabled) {
            withContext(Dispatchers.Main) { message = "AI 未启用：先开启并下载模型" }
            return@io
        }
        ai.enqueueMissing(force = true)
        withContext(Dispatchers.Main) { message = "已检查新增/变更素材并排队索引" }
        refreshAiState()
    }

    fun wipeAi() {
        confirm = ConfirmReq(
            "关闭并删除 AI 数据",
            "将关闭本地 AI，并删除全部 AI 索引（分类建议、人物分组、OCR、语义向量）与已下载模型。" +
                "原文件、正式标签、评分收藏不受影响。此操作不可恢复。",
            "删除 AI 数据与模型",
        ) {
            io {
                // Mutually exclusive with downloads inside ModelManager;
                // the worker is stopped and waited for inside wipeAll.
                ai.wipeAll()
                UiPrefs.put("aiEnabled", "false")
                lastSemanticQuery = null
                lastSemanticVersion = -1L
                lastSemanticResult = emptyList()
                withContext(Dispatchers.Main) {
                    aiEnabled = false
                    aiPaused = false
                    aiCurrentLabel = null
                    modelVerified = emptyMap()
                    selectedPersonId = null
                    personFaces = emptyList()
                    personAssets = emptyMap()
                    detailSuggestions = emptyList()
                    detailPersons = emptyList()
                    detailOcr = null
                    aiSearchNote = null
                    message = "AI 已关闭，索引与模型已删除"
                }
                refreshAiState()
                refresh()
            }
        }
    }

    /**
     * A suggestion decision is bound to the file version it was computed
     * for: if the file changed since, accepting/rejecting the stale
     * suggestion must not write tags or suppress the new version's
     * suggestion. Returns true when the decision may proceed.
     */
    private fun suggestionVersionCurrent(suggestion: Suggestion): Boolean {
        if (suggestion.fileMtimeMs == 0L && suggestion.fileSizeBytes == 0L) return true
        val asset = repo.asset(suggestion.assetId) ?: return false
        return asset.mtimeMs == suggestion.fileMtimeMs &&
            asset.sizeBytes == suggestion.fileSizeBytes
    }

    private fun refreshDetailIfShowing(assetId: Long) {
        if (detailAiAssetId == assetId) loadDetailAi(assetId)
    }

    /** Accepting a suggestion is the only path that writes a formal tag. */
    fun acceptSuggestion(suggestion: Suggestion) = io {
        if (!suggestionVersionCurrent(suggestion)) {
            withContext(Dispatchers.Main) {
                message = "素材已变更，这条建议已过期，未写入标签；重新索引后会生成新建议"
            }
            ai.enqueueMissing(force = true)
            refreshAiState()
            refreshDetailIfShowing(suggestion.assetId)
            return@io
        }
        repo.setTags(
            listOf(suggestion.assetId), listOf(suggestion.category),
            emptyList(), actor = "ai-confirmed",
        )
        ai.store.setSuggestionStatus(suggestion.assetId, suggestion.category, "accepted")
        withContext(Dispatchers.Main) {
            message = "已接受分类「${suggestion.category}」，写入正式标签"
        }
        refreshAiState()
        refreshDetailIfShowing(suggestion.assetId)
        refresh()
    }

    fun rejectSuggestion(suggestion: Suggestion) = io {
        if (!suggestionVersionCurrent(suggestion)) {
            withContext(Dispatchers.Main) {
                message = "素材已变更，这条建议已过期，未记录拒绝；重新索引后会生成新建议"
            }
            ai.enqueueMissing(force = true)
            refreshAiState()
            refreshDetailIfShowing(suggestion.assetId)
            return@io
        }
        ai.store.setSuggestionStatus(suggestion.assetId, suggestion.category, "rejected")
        withContext(Dispatchers.Main) {
            message = "已拒绝「${suggestion.category}」建议，重扫不会再建议这一项"
        }
        refreshAiState()
        refreshDetailIfShowing(suggestion.assetId)
    }

    fun batchAcceptSuggestions() {
        val category = reviewCategory
        io {
            // Full pending set (paged), not just the 500 shown in the list.
            val all = ai.store.allPendingSuggestions(category)
            if (all.isEmpty()) {
                withContext(Dispatchers.Main) { message = "没有待确认的建议" }
                return@io
            }
            withContext(Dispatchers.Main) {
                confirm = ConfirmReq(
                    "批量接受 AI 分类建议",
                    "将全部 ${all.size} 条建议${category?.let { "（类目「$it」）" } ?: ""}写入正式标签？" +
                        "只改索引标签，不移动不删除原文件；之后仍可在标签里移除。" +
                        "已过期（文件已变更）的建议会跳过并报告。",
                    "全部接受",
                ) { executeBatchAccept(all, category) }
            }
        }
    }

    private fun executeBatchAccept(captured: List<Suggestion>, category: String?) = io {
        // Re-check still-pending so a decision made while the confirm was
        // open is not overwritten.
        val stillPending = ai.store.allPendingSuggestions(category)
            .map { it.assetId to it.category }.toHashSet()
        val current = captured.filter { (it.assetId to it.category) in stillPending }
        var accepted = 0
        var skippedStale = 0
        var failed = 0
        val applied = ArrayList<Pair<Long, String>>()
        // Group by category and write tags in chunks.
        for ((category, group) in current.groupBy { it.category }) {
            for (chunk in group.chunked(200)) {
                val fresh = ArrayList<Suggestion>()
                for (s in chunk) {
                    if (suggestionVersionCurrent(s)) fresh.add(s) else skippedStale++
                }
                if (fresh.isEmpty()) continue
                try {
                    repo.setTags(
                        fresh.map { it.assetId }, listOf(category),
                        emptyList(), actor = "ai-confirmed",
                    )
                    applied.addAll(fresh.map { it.assetId to it.category })
                    accepted += fresh.size
                } catch (e: Exception) {
                    failed += fresh.size
                }
            }
        }
        if (applied.isNotEmpty()) {
            ai.store.setSuggestionStatuses(applied, "accepted")
        }
        withContext(Dispatchers.Main) {
            message = buildString {
                append("已接受 $accepted 条分类建议")
                if (skippedStale > 0) append("，跳过已过期 $skippedStale 条")
                if (failed > 0) append("，失败 $failed 条")
            }
        }
        refreshAiState()
        refresh()
    }

    fun batchRejectSuggestions() {
        val category = reviewCategory
        io {
            val all = ai.store.allPendingSuggestions(category)
            if (all.isEmpty()) {
                withContext(Dispatchers.Main) { message = "没有待确认的建议" }
                return@io
            }
            withContext(Dispatchers.Main) {
                confirm = ConfirmReq(
                    "批量拒绝 AI 分类建议",
                    "拒绝全部 ${all.size} 条建议${category?.let { "（类目「$it」）" } ?: ""}？" +
                        "拒绝记录会保留，重扫不会再建议这些项；不影响正式标签。",
                    "全部拒绝",
                ) { executeBatchReject(all, category) }
            }
        }
    }

    private fun executeBatchReject(captured: List<Suggestion>, category: String?) = io {
        val stillPending = ai.store.allPendingSuggestions(category)
            .map { it.assetId to it.category }.toHashSet()
        val keys = captured
            .filter { (it.assetId to it.category) in stillPending }
            .map { it.assetId to it.category }
        var rejected = 0
        for (chunk in keys.chunked(500)) {
            rejected += ai.store.setSuggestionStatuses(chunk, "rejected")
        }
        withContext(Dispatchers.Main) {
            message = "已拒绝 $rejected 条分类建议" +
                if (rejected < captured.size) "（${captured.size - rejected} 条已处理/过期）" else ""
        }
        refreshAiState()
    }

    fun loadDetailAi(assetId: Long) {
        val gen = detailGeneration.incrementAndGet()
        detailAiAssetId = assetId
        scope.launch(Dispatchers.IO) {
            try {
                val suggestions = ai.store.suggestionsForAsset(assetId)
                val faces = ai.store.facesForAsset(assetId)
                val peopleById = ai.store.persons().associateBy { it.id }
                val people = faces.mapNotNull { it.personId }
                    .distinct().mapNotNull { peopleById[it] }
                val ocr = ai.store.ocrForAsset(assetId)
                withContext(Dispatchers.Main) {
                    // Only the latest request for the still-shown asset applies.
                    if (gen != detailGeneration.get() || detailAiAssetId != assetId) {
                        return@withContext
                    }
                    detailSuggestions = suggestions
                    detailPersons = people
                    detailOcr = ocr
                }
            } catch (e: Exception) { /* auxiliary */ }
        }
    }

    fun renamePerson(person: Person, name: String) = io {
        ai.store.renamePerson(person.id, name)
        withContext(Dispatchers.Main) { message = "人物已命名为「${name.trim()}」" }
        refreshAiState()
    }

    fun mergePerson(into: Person, from: Person) {
        confirm = ConfirmReq(
            "合并人物",
            "把「${from.name ?: "未命名人物"}」（${from.assetCount} 个素材）合并到" +
                "「${into.name ?: "未命名人物"}」？只改 AI 分组，不动原文件。",
            "合并",
        ) {
            io {
                ai.store.mergePersons(into.id, from.id)
                withContext(Dispatchers.Main) {
                    if (selectedPersonId == from.id) selectedPersonId = into.id
                    message = "人物已合并"
                }
                refreshAiState()
                refresh()
            }
        }
    }

    fun splitPersonFaces(faceIds: Collection<Long>, expectedPersonId: Long? = selectedPersonId) =
        io {
            if (faceIds.isEmpty()) return@io
            // Store validates every face still belongs to the expected
            // person; stale selections change nothing.
            val newId = ai.store.splitFaces(faceIds, expectedPersonId)
            withContext(Dispatchers.Main) {
                if (newId > 0) {
                    message = "已拆分为新人物分组"
                    selectedPersonId = newId
                } else {
                    message = "勾选的人脸已不属于当前人物，未拆分（请重新勾选）"
                }
            }
            refreshAiState()
            refresh()
        }

    fun removeAssetFromPerson(assetId: Long, person: Person) {
        confirm = ConfirmReq(
            "移出此人",
            "把该素材移出「${person.name ?: "未命名人物"}」后，重新检测也不会把该素材加回此人。此操作不可撤销。",
            "移出",
        ) { doRemoveAssetFromPerson(assetId, person) }
    }

    private fun doRemoveAssetFromPerson(assetId: Long, person: Person) = io {
        ai.store.excludeAssetFromPerson(assetId, person.id)
        withContext(Dispatchers.Main) {
            message = "已把该素材移出「${person.name ?: "未命名人物"}」，重新检测不会加回"
        }
        refreshAiState()
        refresh()
    }

    fun deletePersonGroup(person: Person) {
        confirm = ConfirmReq(
            "删除人物分组",
            "删除「${person.name ?: "未命名人物"}」分组？人脸记录保留但不再归组，下次检测可能重新聚类；不动原文件。",
            "删除分组",
        ) {
            io {
                ai.store.deletePerson(person.id)
                withContext(Dispatchers.Main) {
                    if (selectedPersonId == person.id) selectedPersonId = null
                    message = "人物分组已删除"
                }
                refreshAiState()
                refresh()
            }
        }
    }

    fun cacheStats(): Pair<Long, Long> {
        var bytes = 0L
        var files = 0L
        val dir = repo.dataDir.toFile()
        if (dir.exists()) dir.walkTopDown().forEach { f: File -> if (f.isFile) { bytes += f.length(); files++ } }
        return bytes to files
    }
    // ---- Optimization loop actions -------------------------------------
    @Volatile private var lastProgressAt = 0L
    private fun reportProgress(label: String, done: Int, total: Int) {
        val now = System.currentTimeMillis()
        if (done < total && now - lastProgressAt < 150) return
        lastProgressAt = now
        scope.launch(Dispatchers.Main) {
            progressLabel = label
            progressFraction = if (total > 0) done.toFloat() / total else null
        }
    }

    fun cancelLongTask() {
        repo.cancelScan()
        repo.cancelHashing()
        toolDownloadCancelled = true
        message = "已请求取消当前任务"
    }

    fun createAlbum(name: String, addIds: Collection<Long> = emptyList()) = io {
        val album = repo.createAlbum(name)
        if (addIds.isNotEmpty()) repo.addToAlbum(album.id, addIds)
        withContext(Dispatchers.Main) { message = "已创建相册「${album.name}」" }
        refresh()
    }

    fun renameAlbum(album: Album, name: String) = io {
        repo.renameAlbum(album.id, name, album.description); refresh()
    }

    fun deleteAlbum(album: Album) {
        confirm = ConfirmReq(
            "删除相册",
            "删除相册「${album.name}」？只删除相册与成员关系，不删除任何原文件。",
            "删除相册",
        ) { io { repo.deleteAlbum(album.id); refresh() } }
    }

    fun addToAlbum(albumId: Long, ids: Collection<Long>) = io {
        repo.addToAlbum(albumId, ids)
        withContext(Dispatchers.Main) { message = "已加入相册 ${ids.size} 个素材（可撤销）" }
        refresh()
    }

    fun removeFromAlbum(albumId: Long, ids: Collection<Long>) = io {
        repo.removeFromAlbum(albumId, ids)
        withContext(Dispatchers.Main) { message = "已从相册移除 ${ids.size} 个素材（可撤销）" }
        refresh()
    }

    fun dropOnAlbum(ids: Collection<Long>, album: Album) = addToAlbum(album.id, ids)

    fun createTagGroup(name: String, tags: List<String>) = io {
        repo.createTagGroup(name)
        repo.setTagGroupMembers(repo.tagGroups().first { it.name == name.trim() }.id, tags)
        refresh()
    }

    fun renameTagGroup(group: TagGroup, name: String) = io {
        repo.renameTagGroup(group.id, name); refresh()
    }

    fun deleteTagGroup(group: TagGroup) {
        confirm = ConfirmReq(
            "删除标签分组",
            "删除分组「${group.name}」？标签本身与素材都不受影响。",
            "删除分组",
        ) { io { repo.deleteTagGroup(group.id); refresh() } }
    }

    fun setTagGroupMembers(group: TagGroup, tags: List<String>) = io {
        repo.setTagGroupMembers(group.id, tags); refresh()
    }

    fun renameTag(old: String, new: String) = io {
        repo.renameTag(old, new)
        withContext(Dispatchers.Main) { message = "标签已重命名/合并" }
        refresh()
    }

    fun deleteTag(name: String) {
        confirm = ConfirmReq(
            "删除标签",
            "删除标签「$name」？只移除标签关系，不删除素材；此操作不可撤销。",
            "删除标签",
        ) { io { repo.deleteTag(name); refresh() } }
    }

    fun renameSmartFolder(folder: SmartFolder, name: String) = io {
        repo.renameSmartFolder(folder.id, name); refresh()
    }

    fun duplicateSmartFolder(folder: SmartFolder) = io {
        repo.duplicateSmartFolder(folder.id); refresh()
    }

    fun setCaption(ids: Collection<Long>, caption: String?) = io {
        repo.setCaption(ids, caption)
        withContext(Dispatchers.Main) { message = "说明已保存（可搜索，可撤销）" }
        refresh()
    }

    fun setTakenAt(ids: Collection<Long>, takenAtMs: Long?) = io {
        repo.setTakenAt(ids, takenAtMs)
        withContext(Dispatchers.Main) {
            message = if (takenAtMs == null) "已恢复原始拍摄日期" else "拍摄日期已修改（只改索引，可撤销）"
        }
        refresh()
    }

    fun shiftTakenAt(ids: Collection<Long>, deltaMs: Long) = io {
        repo.shiftTakenAt(ids, deltaMs)
        withContext(Dispatchers.Main) { message = "拍摄日期已平移（只改索引，可撤销）" }
        refresh()
    }

    fun mergeDuplicateGroup(group: DupGroup) {
        val keeper = group.assets.firstOrNull() ?: return
        val losers = group.assets.drop(1)
        if (losers.isEmpty()) return
        confirm = ConfirmReq(
            "合并重复组",
            "保留「${keeper.fileName}」（推荐保留：分辨率/评分/标签最完整），" +
                "把其余 ${losers.size} 份的标签、评分、收藏、颜色、说明与相册汇入保留项，" +
                "其余移入回收站。不会删除全部副本，合并与删除都可在操作记录撤销。",
            "合并并移入回收站",
        ) {
            io {
                repo.mergeDuplicates(keeper.id, losers.map { it.id })
                withContext(Dispatchers.Main) { message = "重复组已合并，保留 1 份" }
                refresh()
                loadDuplicates()
            }
        }
    }

    fun ignoreDuplicateGroup(group: DupGroup) = io {
        repo.ignoreDuplicateGroup(group.kind, group.key, group.assets.map { it.id })
        withContext(Dispatchers.Main) { message = "已忽略该重复组，不再提示" }
        loadDuplicates()
    }

    fun loadStorage() = io {
        val stats = repo.storageStats()
        withContext(Dispatchers.Main) { storageStats = stats }
    }

    fun loadHealthAndCaches() = io {
        val health = repo.healthReport()
        val caches = repo.cacheStats()
        val backupList = repo.backups()
        val pending = repo.pendingRestore()
        val tools = dev.reelisle.core.ExternalTools.statuses()
        withContext(Dispatchers.Main) {
            healthReport = health; cacheStatsState = caches
            backups = backupList; pendingRestorePath = pending
            toolStatuses = tools
        }
    }

    fun clearCache(kinds: Set<String>) {
        confirm = ConfirmReq(
            "清理缓存",
            "清理 ${kinds.joinToString("、")} 缓存？只删可重新生成的缓存，不动原文件、索引、回收站与 AI 模型。",
            "清理",
        ) {
            io {
                val freed = repo.clearCache(kinds)
                withContext(Dispatchers.Main) { message = "缓存已清理，释放 ${freed / 1024} KB" }
                loadHealthAndCaches()
            }
        }
    }

    fun createBackupNow() = io {
        val info = repo.createBackup("manual")
        withContext(Dispatchers.Main) { message = "备份完成：${java.io.File(info.path).name}" }
        loadHealthAndCaches()
    }

    fun stageRestore(backup: BackupInfo) {
        confirm = ConfirmReq(
            "恢复备份",
            "下次启动时用「${java.io.File(backup.path).name}」替换当前索引？当前索引会先自动备份；" +
                "原文件不受影响。恢复前会校验备份完整性。",
            "下次启动恢复",
        ) {
            io {
                repo.stageRestore(java.nio.file.Path.of(backup.path))
                withContext(Dispatchers.Main) { message = "已安排恢复，重启 ReelIsle 后生效" }
                loadHealthAndCaches()
            }
        }
    }

    fun cancelStagedRestore() = io {
        repo.cancelStagedRestore(); loadHealthAndCaches()
    }

    fun relocateRoot(root: RootFolder) = io {
        val dir = chooseDirectory("选择「${root.displayName}」的新位置") ?: return@io
        repo.relocateRoot(root.id, dir.toPath())
        withContext(Dispatchers.Main) { message = "根目录已重新定位，标签与相册保留" }
        refresh()
    }

    fun downloadFfmpeg() {
        val spec = dev.reelisle.core.ExternalTools.downloadSpec
        confirm = ConfirmReq(
            "下载 FFmpeg",
            "下载 FFmpeg ${spec.version}（约 ${spec.bytes / 1024 / 1024} MB，${spec.license}）" +
                "到 ReelIsle 数据目录 tools/？支持断点续传与 SHA-256 校验；" +
                "只安装 ffmpeg/ffprobe 与许可文件。缺失时视频封面、转码与部分格式预览不可用。",
            "开始下载",
        ) {
            toolDownloadCancelled = false
            longTaskLabel = "FFmpeg 下载"
            io {
                dev.reelisle.core.ExternalTools.downloadAndInstall(
                    onProgress = { done, total ->
                        reportProgress(
                            "下载 FFmpeg ${done / 1024 / 1024} / ${total / 1024 / 1024} MB",
                            (done / 1024).toInt(), (total / 1024).toInt(),
                        )
                    },
                    isCancelled = { toolDownloadCancelled },
                )
                withContext(Dispatchers.Main) {
                    progressLabel = null; progressFraction = null; longTaskLabel = null
                    message = "FFmpeg 已安装到数据目录"
                }
                loadHealthAndCaches()
            }
        }
    }

    fun deleteDownloadedFfmpeg() {
        confirm = ConfirmReq(
            "删除已下载工具",
            "删除数据目录中已下载的 FFmpeg 工具文件。视频封面、转码与特殊格式预览将受影响，可重新下载。",
            "删除",
        ) {
            io {
                dev.reelisle.core.ExternalTools.deleteDownloadedTools()
                withContext(Dispatchers.Main) { message = "已删除下载的 FFmpeg 工具" }
                loadHealthAndCaches()
            }
        }
    }

    fun clearIgnoredDuplicates() {
        confirm = ConfirmReq(
            "恢复已忽略的重复组",
            "当前已忽略 $dupIgnoredCount 组。恢复后这些组会重新出现在查重结果中，不删除任何文件。",
            "恢复",
        ) {
            io {
                val cleared = repo.clearIgnoredDuplicates()
                withContext(Dispatchers.Main) { message = "已恢复 $cleared 组被忽略的重复" }
                loadDuplicates()
            }
        }
    }

}
