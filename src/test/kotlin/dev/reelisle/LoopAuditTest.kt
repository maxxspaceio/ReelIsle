package dev.reelisle

import dev.reelisle.data.createRepository
import org.junit.jupiter.api.Assertions.assertEquals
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
    }
}
