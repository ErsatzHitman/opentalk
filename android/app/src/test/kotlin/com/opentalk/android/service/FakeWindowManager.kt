package com.opentalk.android.service

import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.WindowMetrics

/**
 * A [WindowManager] that records what the overlay asks of it and lets tests run the layout pass by hand ([layoutAll]), the
 * way the system does one frame after `addView` / `updateViewLayout`. Everything else is the real manager of the context.
 */
class FakeWindowManager(private val real: WindowManager, private val delegate: Boolean = false) : WindowManager by real {
    class Entry(val view: View, var params: WindowManager.LayoutParams)

    val entries = mutableListOf<Entry>()
    val log = mutableListOf<String>()
    var maximumWindowMetricsCalls = 0
        private set
    var autoLayout = false

    override fun addView(view: View, params: ViewGroup.LayoutParams) {
        val p = params as WindowManager.LayoutParams
        log += "add type=${p.type}"
        entries += Entry(view, p)
        if (delegate) real.addView(view, params) // the view becomes attached, so its frame loop and listeners run
        if (autoLayout) layout(entries.last())
    }

    override fun updateViewLayout(view: View, params: ViewGroup.LayoutParams) {
        val e = entries.firstOrNull { it.view === view } ?: error("updateViewLayout on a view that is not added")
        e.params = params as WindowManager.LayoutParams
        log += "update ${e.params.width}x${e.params.height}"
        if (delegate) real.updateViewLayout(view, params)
        if (autoLayout) layout(e)
    }

    override fun removeView(view: View) {
        log += "remove"
        entries.removeAll { it.view === view }
        if (delegate) real.removeView(view)
    }

    override fun removeViewImmediate(view: View) {
        log += "removeImmediate"
        entries.removeAll { it.view === view }
        if (delegate) real.removeViewImmediate(view)
    }

    override fun getMaximumWindowMetrics(): WindowMetrics {
        maximumWindowMetricsCalls++
        return real.maximumWindowMetrics
    }

    /** The layout pass the system runs for every added window at the size of its params. */
    fun layoutAll() = entries.toList().forEach { layout(it) }

    private fun layout(e: Entry) {
        val w = e.params.width
        val h = e.params.height
        e.view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        e.view.layout(e.params.x, e.params.y, e.params.x + w, e.params.y + h)
    }

    val types: List<Int> get() = entries.map { it.params.type }
}
