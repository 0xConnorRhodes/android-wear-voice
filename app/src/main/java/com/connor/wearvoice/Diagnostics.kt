package com.connor.wearvoice

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local instrumentation for raise-to-talk reliability tuning. All of it
 * is on-device and local: no server telemetry anywhere.
 *
 * Four pieces, all bounded:
 * - Structured events: one logcat line per state change under the
 *   WearVoiceEvents tag (rotates fast) AND the same line appended to
 *   files/diagnostics/events.jsonl, oldest-rotated at 512 KB so the
 *   tail of history survives without growing forever.
 * - Counters in SharedPreferences: arms, confirmed, discarded,
 *   blocked, missed, service starts, plus last-event wall times.
 *   Readable from the Diagnostics screen on any build, debuggable or
 *   not, and exportable over ADB.
 * - A continuous sensor trace ring (the last ~60 s of orientation and
 *   motion values) in memory, always running while the detector runs,
 *   not only around arms. Persisted as a labeled window on every arm,
 *   discard, block, and missed marker, so each window is one dataset
 *   row: triggered, discarded, blocked, or missed. Windows live under
 *   files/diagnostics/windows/, capped at 40, oldest dropped first.
 * - Export: DiagnosticsReceiver copies events + counters + windows to
 *   the public Download store as JSONL, readable over ADB on release
 *   builds where run-as cannot reach the private files dir.
 *
 * The trace row format is the replay format too: a window file fed
 * back through the debug replay hook exercises the identical detector
 * code path real sensor events take.
 */
object Diagnostics {
    const val TAG = "WearVoiceEvents"

    private const val DIR = "diagnostics"
    private const val EVENTS_FILE = "events.jsonl"
    private const val EVENTS_ROTATED = "events.old.jsonl"
    private const val EVENTS_MAX_BYTES = 512L * 1024
    private const val WINDOWS_DIR = "windows"
    private const val WINDOWS_MAX = 40
    private const val PREFS = "diagnostics"

    // Trace ring: ~60 s at the detector's real callback rate (~16 Hz
    // on the UI-rate listener, up to ~50 Hz if a device batches
    // faster); the ring is capped by count, so a fast device still
    // holds a bounded ~25-60 s window.
    private const val TRACE_MAX_ROWS = 1500
    private const val TRACE_TARGET_MS = 60_000L

    private val trace = ArrayDeque<TraceRow>()
    private const val LOCK = "diagnostics-lock"

    /** One sensor sample as stored in the ring and the window files.
     * wx/wy/wz carry the full gyro vector (the twist detector needs
     * the rotation axis, not just its magnitude); rows captured by
     * older builds default them to 0, and the raise path still reads
     * only gyroMag, so old fixtures replay unchanged. */
    data class TraceRow(
        val tMs: Long,
        val gzNorm: Float,
        val gyroMag: Float,
        val onBody: Boolean,
        val screenInteractive: Boolean,
        val wx: Float = 0f,
        val wy: Float = 0f,
        val wz: Float = 0f,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("t", tMs)
            .put("gz", gzNorm.toDouble())
            .put("gy", gyroMag.toDouble())
            .put("ob", if (onBody) 1 else 0)
            .put("sc", if (screenInteractive) 1 else 0)
            .put("wx", wx.toDouble())
            .put("wy", wy.toDouble())
            .put("wz", wz.toDouble())
    }

    // ---- events ----------------------------------------------------

    /**
     * One structured event: logcat + events.jsonl + counters update.
     * [values] carries the detector values that crossed the threshold,
     * the trigger source, and the screen state, so logcat alone can
     * answer "why did this arm fire".
     */
    fun event(context: Context, name: String, values: Map<String, Any?>) {
        val line = JSONObject(values).let { obj ->
            JSONObject()
                .put("t", System.currentTimeMillis())
                .put("event", name)
                .put("v", obj)
        }.toString()
        Log.i(TAG, line)
        appendEventLine(context, line)
    }

    private fun appendEventLine(context: Context, line: String) {
        synchronized(LOCK) {
            try {
                val dir = File(context.filesDir, DIR).apply { mkdirs() }
                val f = File(dir, EVENTS_FILE)
                if (f.length() > EVENTS_MAX_BYTES) {
                    val old = File(dir, EVENTS_ROTATED)
                    old.delete()
                    f.renameTo(old)
                }
                f.appendText(line + "\n")
            } catch (e: Exception) {
                // Diagnostics must never break recording.
                Log.w(TAG, "event append failed: $e")
            }
        }
    }

    // ---- counters --------------------------------------------------

    private fun bump(context: Context, key: String) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit()
            .putInt(key, p.getInt(key, 0) + 1)
            .putLong(key.substringBeforeLast('_') + "_last_ms", System.currentTimeMillis())
            .apply()
    }

    fun onArm(context: Context, source: String) {
        bump(context, "arms")
    }

    fun onConfirmed(context: Context, source: String) {
        bump(context, "confirms")
    }

    fun onDiscarded(context: Context, source: String) {
        bump(context, "discards")
    }

    fun onBlocked(context: Context, reason: String) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit()
            .putInt("blocks", p.getInt("blocks", 0) + 1)
            .putInt("blocks_$reason", p.getInt("blocks_$reason", 0) + 1)
            .putLong("block_last_ms", System.currentTimeMillis())
            .apply()
    }

    fun onMissed(context: Context, source: String) {
        bump(context, "missed")
    }

    fun onRaiseWithoutDown(context: Context) {
        bump(context, "raise_without_down")
    }

    /** A completed twist: toggle, blocked, or a stop action. */
    fun onTwist(context: Context) {
        bump(context, "twists")
    }

    fun onTwistStart(context: Context) {
        bump(context, "twist_starts")
    }

    fun onTwistStop(context: Context) {
        bump(context, "twist_stops")
    }

    fun onTwistBlocked(context: Context, reason: String) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit()
            .putInt("twist_blocks", p.getInt("twist_blocks", 0) + 1)
            .putInt("twist_blocks_$reason", p.getInt("twist_blocks_$reason", 0) + 1)
            .putLong("twist_block_last_ms", System.currentTimeMillis())
            .apply()
    }

    fun onTwistAbort(context: Context) {
        bump(context, "twist_aborts")
    }

    fun onServiceStart(context: Context) {
        bump(context, "service_starts")
    }

    /** Counter + last-time snapshot for the Diagnostics screen. */
    fun counters(context: Context): List<String> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        fun row(name: String, key: String): String {
            val n = p.getInt(key, 0)
            val last = p.getLong(key.substringBeforeLast('_') + "_last_ms", 0L)
            val whenS = if (last > 0) " @ ${fmt.format(Date(last))}" else ""
            return "$name: $n$whenS"
        }
        val rows = mutableListOf<String>(
            row("Arms", "arms"),
            row("Speech confirmed", "confirms"),
            row("Discards (no speech)", "discards"),
            row("Gate blocks", "blocks"),
            row("Missed triggers", "missed"),
            row("Raises w/o lowered", "raise_without_down"),
            row("Service starts", "service_starts"),
            row("Twists", "twists"),
            row("Twist starts", "twist_starts"),
            row("Twist stops", "twist_stops"),
            row("Twist blocks", "twist_blocks"),
            row("Twist aborts", "twist_aborts"),
        )
        for (reason in listOf("offbody", "screen_interactive", "dnd", "mic_unavailable", "recording")) {
            val n = p.getInt("blocks_$reason", 0)
            if (n > 0) rows.add("Blocks: $reason: $n")
        }
        for (reason in listOf("offbody", "mic_unavailable")) {
            val n = p.getInt("twist_blocks_$reason", 0)
            if (n > 0) rows.add("Twist blocks: $reason: $n")
        }
        return rows
    }

    // ---- trace ring ------------------------------------------------

    fun traceAppend(row: TraceRow) {
        synchronized(LOCK) {
            trace.addLast(row)
            while (trace.size > TRACE_MAX_ROWS || trace.first().tMs < row.tMs - TRACE_TARGET_MS * 2) {
                trace.removeFirst()
            }
        }
    }

    /** A snapshot copy of the ring, for persistence and tests. */
    fun traceSnapshot(): List<TraceRow> = synchronized(LOCK) { trace.toList() }

    fun traceClear() = synchronized(LOCK) { trace.clear() }

    // ---- labeled windows -------------------------------------------

    /**
     * Persists the current trace window with a label and the decision
     * context, making it one dataset row. Labels: triggered,
     * discarded, blocked, missed, manual.
     */
    fun persistWindow(
        context: Context,
        label: String,
        event: String,
        meta: Map<String, Any?> = emptyMap(),
    ): Boolean = synchronized(LOCK) {
        try {
            val rows = trace.toList()
            if (rows.isEmpty()) return false
            val dir = File(File(context.filesDir, DIR), WINDOWS_DIR).apply { mkdirs() }
            val f = File(dir, "${System.currentTimeMillis()}_$label.jsonl")
            val header = JSONObject()
                .put("type", "window")
                .put("label", label)
                .put("event", event)
                .put("t0", rows.first().tMs)
                .put("t1", rows.last().tMs)
                .put("meta", JSONObject().also { m ->
                    for ((k, v) in meta) m.put(k, JSONObject.wrap(v))
                })
            f.bufferedWriter().use { w ->
                w.write(header.toString())
                w.write("\n")
                for (r in rows) {
                    w.write(r.toJson().toString())
                    w.write("\n")
                }
            }
            // Bound the set: oldest windows drop first.
            val files = dir.listFiles { it.isFile }?.sortedBy { it.name } ?: emptyList()
            if (files.size > WINDOWS_MAX) {
                for (old in files.take(files.size - WINDOWS_MAX)) old.delete()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "window persist failed: $e")
            false
        }
    }

    // ---- missed-trigger marking --------------------------------------

    // The most recent raise that completed but did not arm (a gate
    // block). The activity entry points call maybeTagMissed right at
    // launch: a long-press start within seconds of an un-armed raise
    // means Connor raised, the gate said no, and he started manually.
    @Volatile
    var lastUnarmedRaiseMs: Long = 0L

    @Volatile
    var lastUnarmedRaiseReason: String = ""

    /** The window after a raise in which a manual start marks it missed. */
    const val MISSED_WINDOW_MS = 5000L

    /**
     * Called from activity entry points (complication tap, assist long
     * press) before any recording starts. Returns true when a recent
     * un-armed raise was found and tagged. Must not touch whatever
     * recording the caller is starting.
     */
    fun maybeTagMissed(context: Context, source: String): Boolean {
        val raise = lastUnarmedRaiseMs
        val now = System.currentTimeMillis()
        if (raise == 0L || now - raise > MISSED_WINDOW_MS) return false
        lastUnarmedRaiseMs = 0L
        val reason = lastUnarmedRaiseReason
        onMissed(context, source)
        event(context, "missed_tagged", mapOf("source" to source, "gate" to reason))
        persistWindow(context, "missed", "missed_tagged", mapOf("source" to source, "gate" to reason))
        return true
    }

    // ---- export ------------------------------------------------------

    /**
     * Writes a single JSONL export (events, counters, all window
     * files) to a destination file the caller chooses. Pure file
     * plumbing; DiagnosticsReceiver points it at the public Download
     * store so ADB can pull it from release builds.
     */
    fun exportTo(context: Context, dest: File): Boolean = synchronized(LOCK) {
        try {
            val dir = File(context.filesDir, DIR)
            dest.bufferedWriter().use { w ->
                w.write(JSONObject()
                    .put("type", "export")
                    .put("exported_at", System.currentTimeMillis())
                    .put("counters", JSONObject().also { c ->
                        for ((k, v) in context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all) {
                            c.put(k, v ?: JSONObject.NULL)
                        }
                    })
                    .toString())
                w.write("\n")
                val events = File(dir, EVENTS_FILE)
                if (events.isFile) events.forEachLine { line -> if (line.isNotBlank()) w.write("$line\n") }
                val rotated = File(dir, EVENTS_ROTATED)
                if (rotated.isFile) rotated.forEachLine { line -> if (line.isNotBlank()) w.write("$line\n") }
                val windows = File(dir, WINDOWS_DIR)
                    .listFiles { it.isFile }
                    ?.sortedBy { it.name }
                    ?: emptyList()
                for (wf in windows) {
                    w.write(JSONObject().put("type", "window_file").put("name", wf.name).toString())
                    w.write("\n")
                    wf.forEachLine { line -> if (line.isNotBlank()) w.write("$line\n") }
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "export failed: $e")
            false
        }
    }

    /** All persisted window files, for the debug replay hook and tests. */
    fun windowFiles(context: Context): List<File> =
        File(File(context.filesDir, DIR), WINDOWS_DIR).listFiles { it.isFile }?.sortedBy { it.name } ?: emptyList()

    /** Parses a window file (header + rows) back into data. */
    fun parseWindow(file: File): Pair<JSONObject, List<TraceRow>> {
        val lines = file.readLines().filter { it.isNotBlank() }
        val header = JSONObject(lines.first())
        val rows = lines.drop(1).map { l ->
            val o = JSONObject(l)
            TraceRow(
                tMs = o.getLong("t"),
                gzNorm = o.getDouble("gz").toFloat(),
                gyroMag = o.getDouble("gy").toFloat(),
                onBody = o.getInt("ob") == 1,
                screenInteractive = o.getInt("sc") == 1,
                wx = o.optDouble("wx", 0.0).toFloat(),
                wy = o.optDouble("wy", 0.0).toFloat(),
                wz = o.optDouble("wz", 0.0).toFloat(),
            )
        }
        return header to rows
    }
}
