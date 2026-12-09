package dev.reelisle.data

import java.nio.file.Path

/**
 * Creates the SQLite-backed library repository rooted at [dataDir]
 * (database, thumbnail/preview caches and app-trash fallback live there;
 * original media files are never copied into it).
 */
fun createRepository(dataDir: Path): LibraryRepository =
    SqliteLibraryRepository(dataDir)
