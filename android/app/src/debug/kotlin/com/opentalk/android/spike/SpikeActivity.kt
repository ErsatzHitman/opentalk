package com.opentalk.android.spike

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

/** Debug-only harness UI for the S1 / S2 gates (framework views only). */
class SpikeActivity : Activity() {
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (12 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        column.addView(label("OpenTalk spike harness  |  Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) ${Build.MANUFACTURER} ${Build.MODEL}"))

        column.addView(section("Setup"))
        column.addView(button("Grant microphone") { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) })
        column.addView(button("Grant notifications (API 33+)") {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        })
        column.addView(button("Display over other apps") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        column.addView(button("Accessibility settings") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })

        column.addView(section("S1: microphone promotion"))
        column.addView(button("Start specialUse FGS (a)") { service(SpikeService.ACTION_START_SPECIAL) })
        column.addView(button("Promote from this activity (b)") { service(SpikeService.ACTION_PROMOTE_FROM_ACTIVITY) })
        column.addView(button("Show APPLICATION overlay (a, variant 1)") { service(SpikeService.ACTION_SHOW_OVERLAY_APP) })
        column.addView(button("Show ACCESSIBILITY overlay (a, variant 2)") { service(SpikeService.ACTION_SHOW_OVERLAY_A11Y) })
        column.addView(button("Hide overlay") { service(SpikeService.ACTION_HIDE_OVERLAY) })
        column.addView(button("Probe: record 2 s now") { service(SpikeService.ACTION_PROBE) })
        column.addView(button("Probe in this activity (no service)") { thread(name = "spike-probe") { SpikeProbe.recordProbe(applicationContext, "activity-direct") } })
        column.addView(label("Notification action and QS tile (add the 'Spike' tile) are the other two promotion paths."))
        column.addView(button("Bootstrap non-focusable 1x1, after 5 s (e)") { service(SpikeService.ACTION_BOOTSTRAP_TEST, delay = 5_000, focusable = false) })
        column.addView(button("Bootstrap normal translucent, after 5 s (e)") { service(SpikeService.ACTION_BOOTSTRAP_TEST, delay = 5_000, focusable = true) })
        column.addView(button("Stop service") { service(SpikeService.ACTION_STOP) })

        column.addView(section("S2: Chrome accessibility tree"))
        column.addView(label("Enable the OpenTalk accessibility service, focus a field in another app, then:"))
        column.addView(button("Dump focused node + SET_TEXT after 5 s") { service(SpikeService.ACTION_DUMP_SET_TEXT, delay = 5_000) })

        column.addView(section("Log"))
        column.addView(button("Clear log") {
            SpikeLog.clear()
            logView.text = ""
        })
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
        }
        column.addView(logView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(ScrollView(this).apply { addView(column) })
    }

    override fun onStart() {
        super.onStart()
        logView.text = SpikeLog.snapshot().joinToString("\n")
        SpikeLog.listener = { line -> logView.append(if (logView.text.isEmpty()) line else "\n$line") }
    }

    override fun onStop() {
        SpikeLog.listener = null
        super.onStop()
    }

    private fun service(action: String, delay: Long = 0, focusable: Boolean = false) {
        val intent = Intent(this, SpikeService::class.java).setAction(action)
        if (delay > 0) intent.putExtra(SpikeService.EXTRA_DELAY_MS, delay)
        intent.putExtra(SpikeBootstrapActivity.EXTRA_FOCUSABLE, focusable)
        if (action == SpikeService.ACTION_STOP) startService(intent) else startForegroundService(intent)
    }

    private fun label(text: String): View = TextView(this).apply { this.text = text }

    private fun section(text: String): View = TextView(this).apply {
        this.text = text
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
    }

    private fun button(text: String, onClick: () -> Unit): Button = Button(this as Context).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
    }
}
