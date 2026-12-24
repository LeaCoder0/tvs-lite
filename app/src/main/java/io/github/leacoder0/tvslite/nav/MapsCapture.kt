package io.github.leacoder0.tvslite.nav

import android.app.Notification
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The "Maps capture" debug mode (default off). While on, every Google Maps
 * notification posted/updated/removed becomes one JSON line in
 * filesDir/maps_capture/capture-<startMs>.jsonl, and each distinct icon (by dHash) is saved once
 * as maps_capture/icons/<hash>.png. Files stay on the phone; nothing is logged to logcat or sent.
 * A line equal to the previous one except for its time is skipped and counted ("dupesBefore").
 */
object MapsCapture {
    const val MAPS_PACKAGE = "com.google.android.apps.maps"
    private const val PREFS = "maps_capture"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_FILE = "file"

    data class Stats(val file: String? = null, val lines: Int = 0, val icons: Int = 0, val skipped: Int = 0)

    private lateinit var app: Context
    private lateinit var prefs: SharedPreferences
    private val json = Json { encodeDefaults = true }
    private val handler: Handler by lazy { Handler(HandlerThread("maps-capture").apply { start() }.looper) }

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private val _stats = MutableStateFlow(Stats())
    val stats: StateFlow<Stats> = _stats.asStateFlow()

    /** Capture-thread state, like [hashes], [lastBody] and [pendingDupes]: touched only on [handler]'s thread. */
    private var current: File? = null
    private val hashes = HashSet<String>()
    private var lastBody: String? = null
    private var pendingDupes = 0

    private val dir get() = File(app.filesDir, "maps_capture")
    private val iconDir get() = File(dir, "icons")

    @Synchronized
    fun init(context: Context) {
        if (::prefs.isInitialized) return
        app = context.applicationContext
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _enabled.value = prefs.getBoolean(KEY_ENABLED, false)
        val name = prefs.getString(KEY_FILE, null)
        if (name != null) handler.post { resume(File(dir, name)) }
    }

    fun setEnabled(on: Boolean) {
        if (on == _enabled.value) return
        if (on) {
            val name = "capture-${System.currentTimeMillis()}.jsonl"
            prefs.edit().putBoolean(KEY_ENABLED, true).putString(KEY_FILE, name).apply()
            handler.post { resume(File(dir, name)) }
        } else {
            prefs.edit().putBoolean(KEY_ENABLED, false).apply()
        }
        _enabled.value = on
    }

    /** Called by [MapsNotificationListener] (main thread) for Maps notifications. */
    fun onEvent(event: String, sbn: StatusBarNotification) {
        if (!_enabled.value || sbn.packageName != MAPS_PACKAGE) return
        val time = System.currentTimeMillis()
        handler.post { if (_enabled.value) record(time, event, sbn) }
    }

    /** Zips maps_capture/ into cacheDir/exports (shared through the existing FileProvider). */
    fun exportZip(context: Context): File {
        val out = File(context.cacheDir, "exports").apply { mkdirs() }
            .let { File(it, "maps-capture-${System.currentTimeMillis()}.zip") }
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                zip.putNextEntry(ZipEntry(f.relativeTo(dir).path))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return out
    }

    /** Opens (or re-opens after a process restart) a capture file and rebuilds its counters. */
    private fun resume(file: File) {
        current = file
        hashes.clear()
        lastBody = null
        pendingDupes = 0
        var lines = 0
        var skipped = 0
        if (file.exists()) file.forEachLine { line ->
            lines++
            runCatching {
                val o = json.parseToJsonElement(line).jsonObject
                skipped += o["dupesBefore"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
                listOf("largeIcon", "smallIcon").forEach { k ->
                    (o[k] as? JsonObject)?.get("hash")?.jsonPrimitive?.content?.let(hashes::add)
                }
            }
        }
        _stats.value = Stats(file.name, lines, hashes.size, skipped)
    }

    @Suppress("DEPRECATION")
    private fun record(time: Long, event: String, sbn: StatusBarNotification) {
        val file = current ?: return
        val n = sbn.notification
        val extras = n.extras ?: Bundle.EMPTY
        val body = buildJsonObject {
            put("event", event)
            put("id", sbn.id)
            put("tag", sbn.tag)
            put("key", sbn.key)
            put("postTime", sbn.postTime)
            put("category", n.category)
            put("flags", n.flags)
            put("ongoing", sbn.isOngoing)
            put("channelId", n.channelId)
            put("when", n.`when`)
            put("group", n.group)
            put("style", extras.getString(Notification.EXTRA_TEMPLATE))
            put("extras", ExtrasJson.toJson(extras, ::expand))
            put("largeIcon", iconInfo { MapsIcons.largeIcon(app, n) })
            put("smallIcon", iconInfo { n.smallIcon?.loadDrawable(app) })
            n.contentView?.let { put("contentView", remoteViewsInfo(it)) }
            n.bigContentView?.let { put("bigContentView", remoteViewsInfo(it)) }
            n.headsUpContentView?.let { put("headsUpContentView", remoteViewsInfo(it)) }
        }
        val text = body.toString()
        if (text == lastBody) {
            pendingDupes++
            _stats.value = _stats.value.copy(skipped = _stats.value.skipped + 1)
            return
        }
        lastBody = text
        val line = JsonObject(
            mapOf("time" to JsonPrimitive(time), "dupesBefore" to JsonPrimitive(pendingDupes)) + body,
        )
        pendingDupes = 0
        runCatching {
            dir.mkdirs()
            file.appendText(line.toString() + "\n")
            _stats.value = _stats.value.copy(file = file.name, lines = _stats.value.lines + 1, icons = hashes.size)
        }
    }

    /** Platform types for [ExtrasJson]: Bundles recurse; images are never stored inline. */
    @Suppress("DEPRECATION")
    private fun expand(v: Any): Any? = when (v) {
        is Bundle -> v.keySet().associateWith { v.get(it) }
        is Bitmap -> "<bitmap ${v.width}x${v.height}>"
        is Icon -> "<icon type=${v.type}>"
        is Drawable -> "<drawable ${v.javaClass.simpleName}>"
        else -> v
    }

    /** dHash + size of an icon, saving a PNG the first time a hash is seen. */
    private fun iconInfo(load: () -> Drawable?): JsonElement = try {
        val d = load()
        if (d == null) JsonPrimitive("none") else {
            val bmp = MapsIcons.toBitmap(d)
            val hash = MapsIcons.hash(bmp)
            if (hashes.add(hash)) {
                iconDir.mkdirs()
                val png = File(iconDir, "$hash.png")
                if (!png.exists()) png.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            buildJsonObject { put("hash", hash); put("w", bmp.width); put("h", bmp.height) }
        }
    } catch (e: Exception) {
        buildJsonObject { put("error", e.javaClass.simpleName) }
    }

    /** Layout id/package, plus the texts of an off-screen apply() when the platform allows it. */
    private fun remoteViewsInfo(rv: RemoteViews): JsonObject = buildJsonObject {
        put("layoutId", rv.layoutId)
        put("package", rv.`package`)
        try {
            val view = rv.apply(app, FrameLayout(app))
            val texts = ArrayList<String>()
            collectTexts(view, texts)
            put("texts", JsonArray(texts.map(::JsonPrimitive)))
        } catch (e: Throwable) {
            put("applyError", e.javaClass.simpleName)
        }
    }

    private fun collectTexts(v: View, out: MutableList<String>) {
        if (v is TextView) v.text?.toString()?.takeIf { it.isNotEmpty() }?.let(out::add)
        if (v is ViewGroup) for (i in 0 until v.childCount) collectTexts(v.getChildAt(i), out)
    }
}
