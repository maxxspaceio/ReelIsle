package dev.reelisle.data

import dev.reelisle.model.*
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.file.Path

/**
 * Single source of truth for the library. All methods are blocking (SQLite / file IO);
 * callers must invoke them off the UI thread. Implementations emit [events] and bump
 * [version] after every mutation so UI and LAN clients can refresh.
 */
interface LibraryRepository : AutoCloseable {
    val events: SharedFlow<LibraryEvent>
    val version: StateFlow<Long>
    val dataDir: Path

    // Roots & scanning
    fun roots(): List<RootFolder>
    fun addRoot(path: Path): RootFolder
    fun removeRoot(rootId: Long)
    fun setRootPinned(rootId: Long, pinned: Boolean)
    fun scanRoot(rootId: Long, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): ScanReport
    fun scanAll(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): ScanReport
    fun startWatching()
    fun stopWatching()

    // Assets & search
    fun assets(filter: AssetFilter = AssetFilter()): List<Asset>
    /** Total matches for [filter] ignoring limit/offset (audit #20). */
    fun assetsTotal(filter: AssetFilter = AssetFilter()): Int =
        assets(filter.copy(limit = 0, offset = 0)).size
    fun asset(id: Long): Asset?
    fun assetMeta(id: Long): AssetMeta?
    fun assetCount(): Int
    fun folderCounts(): Map<String, Int>

    // Organisation
    fun tags(): List<TagInfo>
    fun setTags(assetIds: Collection<Long>, add: Collection<String>, remove: Collection<String>, actor: String = "desktop")
    fun setFavorite(assetIds: Collection<Long>, favorite: Boolean, actor: String = "desktop")
    fun setRating(assetIds: Collection<Long>, rating: Int, actor: String = "desktop")
    fun setColorLabel(assetIds: Collection<Long>, color: String?, actor: String = "desktop")

    // Smart folders
    fun smartFolders(): List<SmartFolder>
    fun saveSmartFolder(name: String, rule: SmartRule): SmartFolder
    fun deleteSmartFolder(id: Long)
    fun smartFolderAssets(id: Long): List<Asset>
    fun smartFolderAssets(id: Long, limit: Int, offset: Int): List<Asset> =
        smartFolderAssets(id).drop(offset).take(limit)

    // File operations (recorded, undoable where possible)
    fun trashAssets(assetIds: Collection<Long>, actor: String = "desktop"): OperationRecord
    fun moveAssets(assetIds: Collection<Long>, targetDir: Path, actor: String = "desktop"): OperationRecord
    fun renameAssets(newNames: Map<Long, String>, actor: String = "desktop"): OperationRecord
    fun operations(limit: Int = 100): List<OperationRecord>
    fun undoOperation(operationId: Long): Boolean

    // Duplicates
    fun computeHashes(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> })
    fun duplicateGroups(kind: String, phashThreshold: Int = 5): List<DupGroup>

    // Thumbnails / previews (generated on demand into disk cache; null = placeholder)
    fun thumbnailPath(asset: Asset, size: Int = 256): Path?
    fun previewPath(asset: Asset): Path?
    /** Cached frame near [seconds] for video scrub previews. */
    fun framePath(asset: Asset, seconds: Double): Path?

    // Devices & pairing
    fun createPairingCode(): String
    fun pair(code: String, deviceName: String, userAgent: String?): PairResult?
    fun deviceByToken(token: String): DeviceInfo?
    fun devices(): List<DeviceInfo>
    fun setDeviceCanDelete(deviceId: Long, canDelete: Boolean)
    /** Per-device permissions; takes effect on the device's next request. */
    fun setDevicePermissions(deviceId: Long, canBrowse: Boolean, canDelete: Boolean, canUpload: Boolean)
    /** Small persisted settings (schema_meta), e.g. the phone-upload inbox folder. */
    fun getSetting(key: String): String?
    fun setSetting(key: String, value: String?)
    /** Emits a transcode progress event for SSE subscribers (desktop + phones). */
    fun notifyTranscodeProgress(jobId: String, progress: Double, done: Boolean, deviceId: Long? = null)
    fun revokeDevice(deviceId: Long)
    /** Rotates the token of an existing device (HTTP->HTTPS migration); null when revoked/unknown. */
    fun rotateDeviceToken(deviceId: Long): PairResult?

    // Backup / export
    fun exportMetadataJson(): String
    fun importMetadataJson(json: String): ImportReport

    // ---- Optimization loop: organisation / health / backup ----
    fun albums(): List<Album>
    fun createAlbum(name: String, description: String? = null): Album
    fun renameAlbum(albumId: Long, name: String, description: String? = null)
    fun deleteAlbum(albumId: Long)
    fun setAlbumCover(albumId: Long, assetId: Long?)
    fun addToAlbum(albumId: Long, assetIds: Collection<Long>, actor: String = "desktop")
    fun removeFromAlbum(albumId: Long, assetIds: Collection<Long>, actor: String = "desktop")
    fun albumIdsForAsset(assetId: Long): List<Long>

    fun tagGroups(): List<TagGroup>
    fun createTagGroup(name: String, color: String? = null): TagGroup
    fun renameTagGroup(groupId: Long, name: String)
    fun deleteTagGroup(groupId: Long)
    fun setTagGroupMembers(groupId: Long, tagNames: Collection<String>)
    fun renameTag(oldName: String, newName: String)
    fun mergeTags(sourceName: String, targetName: String)
    fun deleteTag(name: String)

    fun renameSmartFolder(id: Long, name: String)
    fun duplicateSmartFolder(id: Long): SmartFolder?
    fun updateSmartFolder(id: Long, name: String, rule: SmartRule): SmartFolder
    fun smartRule(id: Long): SmartRule?

    fun setCaption(assetIds: Collection<Long>, caption: String?, actor: String = "desktop")
    fun setTakenAt(assetIds: Collection<Long>, takenAtMs: Long?, actor: String = "desktop")
    fun shiftTakenAt(assetIds: Collection<Long>, deltaMs: Long, actor: String = "desktop")

    /** Recommended keeper first; merges metadata into keeper, trashes losers. */
    fun recommendedKeeper(assets: List<Asset>): Asset?
    fun mergeDuplicates(keeperId: Long, loserIds: Collection<Long>, actor: String = "desktop"): OperationRecord
    fun ignoreDuplicateGroup(kind: String, key: String, assetIds: Collection<Long>)
    fun ignoredDuplicateKeys(): Set<String>
    /** Forget all ignored duplicate groups; returns how many were cleared. */
    fun clearIgnoredDuplicates(): Int

    fun storageStats(): StorageStats
    fun healthReport(): HealthReport
    fun relocateRoot(rootId: Long, newPath: Path): RootFolder
    fun cacheStats(): CacheStats
    fun clearCache(kinds: Collection<String>): Long

    fun createBackup(reason: String = "manual"): BackupInfo
    fun backups(): List<BackupInfo>
    /** Stages a restore that takes effect on next launch; validates first. */
    fun stageRestore(backupPath: Path)
    fun pendingRestore(): String?
    fun cancelStagedRestore()
    fun maybeAutoBackup(): BackupInfo?

    fun cancelScan()
    fun cancelHashing()
}
