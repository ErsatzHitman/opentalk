package com.opentalk.android.access

/** Small LRU bounded by entry count and by total weight (bytes). Thread safe. Values heavier than [maxWeight] are not kept. */
internal class IconCache<K : Any, V : Any>(
    private val maxEntries: Int,
    private val maxWeight: Long,
    private val weigh: (V) -> Long,
) {
    private val map = LinkedHashMap<K, V>(16, 0.75f, true)
    private var weight = 0L

    @Synchronized
    fun get(key: K): V? = map[key]

    @Synchronized
    fun put(key: K, value: V) {
        val w = weigh(value)
        map.remove(key)?.let { weight -= weigh(it) }
        if (w > maxWeight) return
        map[key] = value
        weight += w
        val it = map.entries.iterator()
        while ((map.size > maxEntries || weight > maxWeight) && it.hasNext()) {
            val eldest = it.next()
            weight -= weigh(eldest.value)
            it.remove()
        }
    }

    @get:Synchronized
    val size: Int get() = map.size

    @get:Synchronized
    val totalWeight: Long get() = weight
}
