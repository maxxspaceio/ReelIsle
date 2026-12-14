package dev.reelisle.model

import kotlinx.serialization.Serializable

@Serializable
data class RootFolder(
    val id: Long, val absPath: String, val displayName: String,
    val pinned: Boolean = false, val status: String = "online",
    val lastScanAt: Long? = null, val assetCount: Int = 0,
)

@Serializable
data class Asset(
    val id: Long, val rootId: Long, val relPath: String, val absolutePath: String,
    val fileName: String, val ext: String, val mediaType: String, // image|video|gif
    val sizeBytes: Long, val mtimeMs: Long,
    val width: Int? = null, val height: Int? = null, val durationMs: Long? = null,
    val rating: Int = 0, val favorite: Boolean = false, val colorLabel: String? = null,
    val status: String = "active", val addedAt: Long = 0,
    val tags: List<String> = emptyList(),
    val sha256: String? = null, val phash: String? = null,
    /** User caption (index only, never written to the file). */
    val caption: String? = null,
    /** Effective taken time: user override, else EXIF/video time, else null. */
    val takenAtMs: Long? = null,
    val takenAtOverrideMs: Long? = null,
)

@Serializable
data class AssetMeta(
    val assetId: Long, val takenAtMs: Long? = null,
    val cameraMake: String? = null, val cameraModel: String? = null, val lens: String? = null,
    val aperture: String? = null, val shutter: String? = null, val iso: Int? = null,
    val focalLength: String? = null, val hasGps: Boolean = false,
    val videoCodec: String? = null, val audioCodec: String? = null,
    val fps: Double? = null, val bitrate: Long? = null,
    val caption: String? = null,
    val takenAtOverrideMs: Long? = null,
) {
    val effectiveTakenAtMs: Long? get() = takenAtOverrideMs ?: takenAtMs
}

@Serializable
data class TagInfo(val id: Long, val name: String, val count: Int = 0)

@Serializable
data class Album(
    val id: Long, val name: String, val description: String? = null,
    val coverAssetId: Long? = null, val count: Int = 0, val sortOrder: Int = 0,
)

@Serializable
data class TagGroup(
    val id: Long, val name: String, val color: String? = null,
    val tags: List<String> = emptyList(), val count: Int = 0, val sortOrder: Int = 0,
)

@Serializable
data class SmartFolder(
    val id: Long, val name: String, val ruleJson: String,
    val sort: String = "added_desc", val layout: String = "masonry",
)

@Serializable
data class SmartRule(
    val query: String = "", val mediaType: String? = null, val favoriteOnly: Boolean = false,
    val minRating: Int = 0, val maxRating: Int? = null, val tag: String? = null, val colorLabel: String? = null,
    val tagsAll: List<String> = emptyList(), val tagsAny: List<String> = emptyList(),
    val tagsNone: List<String> = emptyList(), val albumId: Long? = null,
    val rootId: Long? = null, val ext: String? = null,
    val minSizeBytes: Long? = null, val maxSizeBytes: Long? = null,
    val takenFromMs: Long? = null, val takenToMs: Long? = null,
    val folderPrefix: String? = null, val sort: String = "added_desc",
    val layout: String = "masonry",
    /** Portable references for export/import across libraries: numeric
     *  albumId/rootId are library-local and meaningless elsewhere. */
    val albumName: String? = null, val rootName: String? = null,
)

data class AssetFilter(
    val query: String = "", val mediaType: String? = null, val favoriteOnly: Boolean = false,
    val minRating: Int = 0, val tag: String? = null, val rootId: Long? = null,
    val colorLabel: String? = null, val sort: String = "added_desc",
    val includeMissing: Boolean = false,
    val albumId: Long? = null, val albumName: String? = null,
    val tagsAll: List<String> = emptyList(), val tagsAny: List<String> = emptyList(),
    val tagsNone: List<String> = emptyList(), val ext: String? = null,
    val minSizeBytes: Long? = null, val maxSizeBytes: Long? = null,
    val takenFromMs: Long? = null, val takenToMs: Long? = null,
    val folderPrefix: String? = null, val maxRating: Int? = null,
    /** Page size; <= 0 means "no limit" (the default: never silently
     *  truncate a library larger than an arbitrary cap, audit #20).
     *  Callers that page pass an explicit positive limit + offset and
     *  can read the full match count via assetsTotal(). */
    val limit: Int = 0, val offset: Int = 0,
)

@Serializable
data class OperationRecord(
    val id: Long, val kind: String, val actor: String, val summary: String,
    val status: String, val createdAt: Long, val itemCount: Int = 0,
)

@Serializable
data class DeviceInfo(
    val id: Long, val name: String, val canDelete: Boolean = false,
    val pairedAt: Long = 0, val lastSeenAt: Long? = null, val revoked: Boolean = false,
    /** Browse is on by default after pairing; delete/upload default off. */
    val canBrowse: Boolean = true,
    val canUpload: Boolean = false,
)

data class ScanReport(val added: Int = 0, val updated: Int = 0, val missing: Int = 0, val skipped: Int = 0, val total: Int = 0)
data class DupGroup(val kind: String, val key: String, val assets: List<Asset>)
data class PairResult(val device: DeviceInfo, val token: String)
data class ImportReport(val matched: Int = 0, val unmatched: Int = 0, val tagsApplied: Int = 0)

sealed interface LibraryEvent {
    data class AssetUpdated(val assetId: Long) : LibraryEvent
    data class AssetDeleted(val assetId: Long) : LibraryEvent
    data class AssetAdded(val assetId: Long) : LibraryEvent
    data object LibraryChanged : LibraryEvent
    data class DeviceRevoked(val deviceId: Long) : LibraryEvent
    data class DeviceUpdated(val deviceId: Long) : LibraryEvent
    data class TranscodeProgress(val jobId: String, val progress: Double, val done: Boolean, val deviceId: Long? = null) : LibraryEvent
}

@Serializable
data class StorageBucket(val key: String, val label: String, val count: Int, val bytes: Long)

data class StorageStats(
    val totalCount: Int = 0, val totalBytes: Long = 0,
    val byFolder: List<StorageBucket> = emptyList(),
    val byType: List<StorageBucket> = emptyList(),
    val byExt: List<StorageBucket> = emptyList(),
    val byMonth: List<StorageBucket> = emptyList(),
    val reclaimableBytes: Long = 0, val missingCount: Int = 0,
)

data class HealthReport(
    val integrity: String = "unknown", val foreignKeyIssues: Int = 0,
    val activeCount: Int = 0, val missingCount: Int = 0, val offlineCount: Int = 0,
    val trashedCount: Int = 0, val hashedCount: Int = 0, val hashFailures: Int = 0,
    val orphanThumbnails: Int = 0, val dbBytes: Long = 0, val walBytes: Long = 0,
    val diskFreeBytes: Long = 0, val missingSample: List<Asset> = emptyList(),
)

data class CacheBucket(val kind: String, val label: String, val bytes: Long, val files: Int)
data class CacheStats(val buckets: List<CacheBucket> = emptyList()) {
    val totalBytes: Long get() = buckets.sumOf { it.bytes }
}

data class BackupInfo(
    val path: String, val createdAt: Long, val bytes: Long,
    val assetCount: Int = 0, val schemaVersion: Int = 0, val valid: Boolean = true,
)
