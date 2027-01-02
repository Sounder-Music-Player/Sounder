package org.nov0caina.sounder.online.db

import android.net.TestUri
import androidx.sqlite.db.SupportSQLiteDatabase
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.nov0caina.sounder.music.MusicRepositoryImpl

class OnlinePlaylistTrackOrderingTest {

    @Test
    fun migration_8_9_addsPositionColumnWithZeroDefault() {
        assertNotNull(OnlineDatabase.MIGRATION_8_9)
        assertEquals(8, OnlineDatabase.MIGRATION_8_9.startVersion)
        assertEquals(9, OnlineDatabase.MIGRATION_8_9.endVersion)

        val statements = mutableListOf<String>()
        val dbProxy = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                statements += args[0] as String
            }
            null
        } as SupportSQLiteDatabase

        OnlineDatabase.MIGRATION_8_9.migrate(dbProxy)

        assertTrue(
            statements.any {
                it.contains("ALTER TABLE `online_playlist_tracks` ADD COLUMN `position` INTEGER NOT NULL DEFAULT 0")
            }
        )
    }

    @Test
    fun buildOnlineTracksMap_preservesExplicitPositionOrderAndTieBreaksByInputOrder() {
        val entities = listOf(
            OnlinePlaylistTrackEntity(
                playlistName = "Migrated",
                songUid = "uid-3",
                trackId = "vid3",
                title = "Third",
                artist = "Artist C",
                album = "Album",
                durationMs = 180_000L,
                artworkUrl = null,
                position = 2,
            ),
            OnlinePlaylistTrackEntity(
                playlistName = "Migrated",
                songUid = "uid-1",
                trackId = "vid1",
                title = "First",
                artist = "Artist A",
                album = "Album",
                durationMs = 190_000L,
                artworkUrl = null,
                position = 0,
            ),
            OnlinePlaylistTrackEntity(
                playlistName = "Migrated",
                songUid = "uid-2",
                trackId = "vid2",
                title = "Second",
                artist = "Artist B",
                album = "Album",
                durationMs = 200_000L,
                artworkUrl = null,
                position = 1,
            ),
        )

        val map = MusicRepositoryImpl.buildOnlineTracksMap(
            onlineTracks = entities,
            uriParser = TestUri::parse,
        )

        val ordered = map["migrated"].orEmpty()
        assertEquals(listOf("vid1", "vid2", "vid3"), ordered.map { it.onlineTrack.id })
    }
}
