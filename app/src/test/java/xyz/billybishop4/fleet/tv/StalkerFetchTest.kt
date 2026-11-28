package xyz.billybishop4.fleet.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure tests for the bounded session cache map behind StalkerClient's session reuse. */
class StalkerFetchTest {
    @Test fun lruEvictsEldestPastCapacity() {
        val map = LruMap<String, Int>(2)
        map.put("a", 1); map.put("b", 2); map.put("c", 3)
        assertNull(map["a"])
        assertEquals(2, map["b"])
        assertEquals(3, map["c"])
        assertEquals(2, map.size)
    }

    @Test fun lruGetRefreshesEvictionOrder() {
        val map = LruMap<String, Int>(2)
        map.put("a", 1); map.put("b", 2)
        // Reading "a" makes "b" the eldest, so "b" is the one evicted next.
        assertEquals(1, map["a"])
        map.put("c", 3)
        assertEquals(1, map["a"])
        assertNull(map["b"])
        assertEquals(3, map["c"])
    }

    @Test fun lruEvictionNotifiesWithTheEvictedValue() {
        // StalkerClient relies on this to invalidate an evicted session's
        // token instead of just dropping the reference.
        val evicted = mutableListOf<Int>()
        val map = LruMap<String, Int>(2) { evicted += it }
        map.put("a", 1); map.put("b", 2); map.put("c", 3)
        assertEquals(listOf(1), evicted)
        map.remove("b")
        assertEquals(listOf(1), evicted)
    }

    @Test fun lruPutReplacesWithoutGrowingAndRemoveWorks() {
        val map = LruMap<String, Int>(2)
        map.put("a", 1); map.put("a", 2)
        assertEquals(1, map.size)
        assertEquals(2, map["a"])
        assertEquals(2, map.remove("a"))
        assertNull(map["a"])
        assertEquals(0, map.size)
    }
}
