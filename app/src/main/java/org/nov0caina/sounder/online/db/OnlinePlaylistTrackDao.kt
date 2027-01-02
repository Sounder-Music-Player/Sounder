package org.nov0caina.sounder.online.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface OnlinePlaylistTrackDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdate(track: OnlinePlaylistTrackEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(tracks: List<OnlinePlaylistTrackEntity>)

    @Query("SELECT * FROM online_playlist_tracks WHERE playlistName = :playlistName ORDER BY position ASC, rowid ASC")
    suspend fun getByPlaylistName(playlistName: String): List<OnlinePlaylistTrackEntity>

    @Query("SELECT * FROM online_playlist_tracks ORDER BY position ASC, rowid ASC")
    suspend fun getAll(): List<OnlinePlaylistTrackEntity>

    @Query("SELECT * FROM online_playlist_tracks ORDER BY position ASC, rowid ASC")
    fun observeAll(): Flow<List<OnlinePlaylistTrackEntity>>

    @Query("SELECT MAX(position) FROM online_playlist_tracks WHERE playlistName = :playlistName")
    suspend fun getMaxPosition(playlistName: String): Int?

    @Query("SELECT * FROM online_playlist_tracks WHERE playlistName = :playlistName AND trackId = :trackId LIMIT 1")
    suspend fun getByPlaylistAndTrackId(playlistName: String, trackId: String): OnlinePlaylistTrackEntity?

    @Query("DELETE FROM online_playlist_tracks WHERE playlistName = :playlistName AND songUid = :songUid")
    suspend fun delete(playlistName: String, songUid: String)

    @Query("DELETE FROM online_playlist_tracks WHERE playlistName = :playlistName")
    suspend fun deleteForPlaylist(playlistName: String)
}
