package dev.reelisle

import dev.reelisle.data.createRepository
import org.junit.jupiter.api.Assertions.*
import dev.reelisle.model.SearchSyntax
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** Regression tests from the 2026-12-14 UI/UX + full-function loop audit. */
class LoopAuditTest {
    @TempDir lateinit var tmp: Path

    @Test fun upsertReturningIdIsNotStaleRowid() {
        val repo = createRepository(tmp.resolve("data"))
        val first = repo.createAlbum("假期")
        // Move last_insert_rowid elsewhere, then upsert the same album:
        // the conflict-update path must still return the album's own id.
        repo.createAlbum("另一个")
        repo.createTagGroup("组")
        val again = repo.createAlbum("假期")
        assertEquals(first.id, again.id)
        assertEquals(2, repo.albums().size)

        val group = repo.createTagGroup("风景组")
        repo.createAlbum("第三个")
        val groupAgain = repo.createTagGroup("风景组")
        assertEquals(group.id, groupAgain.id)
        // Windows: an open SQLite file blocks @TempDir cleanup.
        repo.close()
    }

    @Test fun searchSyntaxNegationFavAndBounds() {
        // Negation only supports -tag:; others degrade with an error,
        // never silently execute as a positive condition.
        val neg = SearchSyntax.parse("-type:video")
        assertEquals(1, neg.errors.size)
        assertNull(neg.filter.mediaType)
        assertTrue(SearchSyntax.parse("-tag:截图").errors.isEmpty())
        // fav: invalid value is an error, not "unlimited".
        assertEquals(1, SearchSyntax.parse("fav:banana").errors.size)
        assertTrue(SearchSyntax.parse("fav:false").errors.isEmpty())
        // rating:>5 / <0 keep impossible bounds (no results), not clamped.
        assertEquals(6, SearchSyntax.parse("rating:>5").filter.minRating)
        assertEquals(-1, SearchSyntax.parse("rating:<0").filter.maxRating)
        // Reversed ranges are errors.
        assertEquals(1, SearchSyntax.parse("size:100MB..1MB").errors.size)
        assertEquals(1, SearchSyntax.parse("date:2026-06-01..2026-01-01").errors.size)
        // Quoted values with spaces stay one condition.
        val album = SearchSyntax.parse("album:\"我的 假期\"")
        assertTrue(album.errors.isEmpty())
        assertEquals("我的 假期", album.filter.albumName)
    }
}
