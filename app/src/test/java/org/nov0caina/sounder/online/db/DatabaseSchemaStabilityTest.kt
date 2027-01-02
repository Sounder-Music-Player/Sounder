package org.nov0caina.sounder.online.db

import androidx.room.RoomOpenDelegate
import org.junit.Assert.assertEquals
import org.junit.Test
import org.nov0caina.sounder.playback.persist.PersistenceDatabase_Impl

class DatabaseSchemaStabilityTest {

    @Test
    fun onlineDatabase_preservesV9SchemaAndIdentityHashes() {
        val db = OnlineDatabase_Impl()
        val method = OnlineDatabase_Impl::class.java.getDeclaredMethod("createOpenDelegate")
        method.isAccessible = true
        val delegate = method.invoke(db) as RoomOpenDelegate

        assertEquals(9, delegate.version)
        assertEquals("708a190e489e2039304af1640a5b6a90", delegate.identityHash)
        assertEquals("881b4bfec6ee6e77d3ca0fd101a2a783", delegate.legacyIdentityHash)
    }

    @Test
    fun persistenceDatabase_preservesV38SchemaAndIdentityHashes() {
        val db = PersistenceDatabase_Impl()
        val method = PersistenceDatabase_Impl::class.java.getDeclaredMethod("createOpenDelegate")
        method.isAccessible = true
        val delegate = method.invoke(db) as RoomOpenDelegate

        assertEquals(38, delegate.version)
        assertEquals("7d90b617a5430f4fde4d4adc363d824a", delegate.identityHash)
        assertEquals("36d921b11ecd9339910a4b8e0003cccb", delegate.legacyIdentityHash)
    }
}
