package com.varun.obsidian.core.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class StableTrackKeysTest {
    @Test
    fun keysRemainStableWhenListIsFiltered() {
        val all = listOf("a", "b", "a")
        val keyed = keyedTracks(all) { it }
        assertEquals(listOf("a", "b", "a#1"), keyed.map { it.key })

        val filtered = keyed.filter { it.item == "a" }
        assertEquals(listOf("a", "a#1"), filtered.map { it.key })
        assertEquals(keyed[0].key, filtered[0].key)
        assertEquals(keyed[2].key, filtered[1].key)
    }

    @Test
    fun duplicateIdsStillReceiveDistinctKeys() {
        val keyed = keyedTracks(listOf("a", "a")) { it }
        assertNotEquals(keyed[0].key, keyed[1].key)
    }
}
