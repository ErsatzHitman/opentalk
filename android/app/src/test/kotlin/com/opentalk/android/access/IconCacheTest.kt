package com.opentalk.android.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class IconCacheTest {
    @Test
    fun evictsByEntryCount() {
        val c = IconCache<String, String>(maxEntries = 2, maxWeight = 1000) { 1 }
        c.put("a", "1"); c.put("b", "2"); c.get("a"); c.put("c", "3")
        assertNotNull(c.get("a"))
        assertNull(c.get("b"))
        assertNotNull(c.get("c"))
        assertEquals(2, c.size)
    }

    @Test
    fun evictsByWeight() {
        val c = IconCache<String, Int>(maxEntries = 16, maxWeight = 100) { it.toLong() }
        c.put("a", 60); c.put("b", 30); c.put("c", 30)
        assertNull(c.get("a"))
        assertEquals(60L, c.totalWeight)
    }

    @Test
    fun valueHeavierThanTheBudgetIsNotKept() {
        val c = IconCache<String, Int>(maxEntries = 16, maxWeight = 100) { it.toLong() }
        c.put("a", 10)
        c.put("big", 101)
        assertNull(c.get("big"))
        assertNotNull(c.get("a"))
    }

    @Test
    fun replacingAKeyAdjustsTheWeight() {
        val c = IconCache<String, Int>(maxEntries = 16, maxWeight = 100) { it.toLong() }
        c.put("a", 50); c.put("a", 20)
        assertEquals(20L, c.totalWeight)
        assertEquals(1, c.size)
    }
}
