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
)

@Serializable
data class AssetMeta(
    val assetId: Long, val takenAtMs: Long? = null,
    val cameraMake: String? = null, val cameraModel: String? = null, val lens: String? = null,
    val aperture: String? = null, val shutter: String? = null, val iso: Int? = null,
    val focalLength: String? = null, val hasGps: Boolean = false,
    val videoCodec: String? = null, val audioCodec: String? = null,
    val fps: Double? = null, val bitrate: Long? = null,
)

@Serializable
data class TagInfo(val id: Long, val name: String, val count: Int = 0)

@Serializable
data class SmartFolder(val id: Long, val name: String, val ruleJson: String)

@Serializable
data class SmartRule(
    val query: String = "", val mediaType: String? = null, val favoriteOnly: Boolean = false,
    val minRating: Int = 0, val tag: String? = null, val colorLabel: String? = null,
)

data class AssetFilter(
    val query: String = "", val mediaType: String? = null, val favoriteOnly: Boolean = false,
    val minRating: Int = 0, val tag: String? = null, val rootId: Long? = null,
    val colorLabel: String? = null, val sort: String = "added_desc",
    val includeMissing: Boolean = false,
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
    data class TranscodeProgress(val jobId: String, val progress: Double, val done: Boolean) : LibraryEvent
}
