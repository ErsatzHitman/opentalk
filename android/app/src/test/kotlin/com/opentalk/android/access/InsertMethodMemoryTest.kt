package com.opentalk.android.access

import com.opentalk.android.model.InsertResult.Inserted.Method
import org.junit.Assert.assertEquals
import org.junit.Test

class InsertMethodMemoryTest {
    @Test
    fun defaultOrderIsSetTextThenPaste() {
        assertEquals(listOf(Method.SET_TEXT, Method.PASTE), InsertMethodMemory().preferred("com.a"))
        assertEquals(listOf(Method.SET_TEXT, Method.PASTE), InsertMethodMemory().preferred(null))
    }

    @Test
    fun rememberedPasteComesFirst() {
        val m = InsertMethodMemory()
        m.remember("com.a", Method.PASTE)
        assertEquals(listOf(Method.PASTE, Method.SET_TEXT), m.preferred("com.a"))
        assertEquals(listOf(Method.SET_TEXT, Method.PASTE), m.preferred("com.b"))
    }

    @Test
    fun rememberedSetTextOverwritesPaste() {
        val m = InsertMethodMemory()
        m.remember("com.a", Method.PASTE)
        m.remember("com.a", Method.SET_TEXT)
        assertEquals(listOf(Method.SET_TEXT, Method.PASTE), m.preferred("com.a"))
    }

    @Test
    fun unknownPackageIsNeverRemembered() {
        val m = InsertMethodMemory()
        m.remember(null, Method.PASTE)
        assertEquals(0, m.size)
    }

    @Test
    fun lruEvictsTheLeastRecentlyUsedAt64() {
        val m = InsertMethodMemory()
        for (i in 0 until 64) m.remember("p$i", Method.PASTE)
        assertEquals(64, m.size)
        m.preferred("p0") // touch p0: p1 is now the eldest
        m.remember("p64", Method.PASTE)
        assertEquals(64, m.size)
        assertEquals(InsertMethodMemory.PASTE_FIRST, m.preferred("p0"))
        assertEquals(InsertMethodMemory.DEFAULT, m.preferred("p1"))
        assertEquals(InsertMethodMemory.PASTE_FIRST, m.preferred("p64"))
    }

    @Test
    fun clearForgetsEverything() {
        val m = InsertMethodMemory()
        m.remember("com.a", Method.PASTE)
        m.clear()
        assertEquals(InsertMethodMemory.DEFAULT, m.preferred("com.a"))
    }
}
