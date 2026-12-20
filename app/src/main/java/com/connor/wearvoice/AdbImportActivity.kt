package com.connor.wearvoice

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.connor.wearvoice.data.AdbImport
import com.connor.wearvoice.data.AdbImportApplier
import com.connor.wearvoice.data.ImportBundle
import com.connor.wearvoice.data.ImportSectionResult
import com.connor.wearvoice.data.SettingsImport
import kotlinx.coroutines.launch

import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The screen twin of the ADB settings import: `adb shell am start -n
 * com.connor.wearvoice/.AdbImportActivity --es content "$(cat blob.json)"`
 * (exported, explicit component only — no intent filter). An activity
 * cannot verify who started it, so this surface NEVER applies
 * silently: it renders [AdbImport.Gate] — refused → the raw reason;
 * otherwise the field-names-only summary with the one approval tap
 * the in-app import has, plus the "Allow future ADB imports"
 * checkbox that arms the provider's silent path. Results land in
 * logcat under AdbSettingsImport and raw on screen; values never
 * appear in either. The uid-verified silent path lives in
 * [AdbImportProvider].
 */
class AdbImportActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleImportIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // am start onto a task where this activity is already on top
        // (the previous screen still showing results) lands here.
        setIntent(intent)
        handleImportIntent(intent)
    }

    private fun handleImportIntent(intent: Intent?) {
        // The --es path form: the file must be somewhere this app can
        // read (its own dirs, or anything on rooted/emulator devices).
        // Shared storage paths fail on modern Android; --es content
        // never has that problem and is the documented form.
        var blobText = intent?.getStringExtra(AdbImport.EXTRA_CONTENT)
            ?.takeIf { it.isNotBlank() }
        var pathError: AdbImport.Gate.Refused? = null
        if (blobText == null) {
            intent?.getStringExtra(AdbImport.EXTRA_PATH)?.let { path ->
                try {
                    blobText = java.io.File(path).readText()
                } catch (e: Exception) {
                    // The raw cause names the path — screen only, never logged.
                    pathError = AdbImport.Gate.Refused(
                        "path_unreadable",
                        "Cannot read $path: $e. On modern Android this app cannot " +
                            "read shared storage paths; pass the blob with --es content.",
                        null,
                    )
                }
            }
        }

        // fromVerifiedAdb=false: the screen always asks. Nothing here is
        // ever written without the Import tap.
        when (val gate = pathError ?: AdbImport.gate(false, blobText, AdbImport.approved(this))) {
            is AdbImport.Gate.Refused -> {
                Log.w(AdbImport.TAG, "RESULT REJECTED reason=${gate.reason}")
                showRejected(gate)
            }
            is AdbImport.Gate.Ready -> applyAndProbe(gate.bundle)
            is AdbImport.Gate.Confirm -> showConfirm(gate.bundle)
        }
    }

    // ------------------------------------------------------------------
    // apply + probes: through AdbImportApplier, the same store setters
    // and probe calls the settings import section uses, then the
    // logcat result lines.

    private fun applyAndProbe(bundle: ImportBundle) {
        lifecycleScope.launch {
            val (applied, tests) = AdbImportApplier.applyAndProbe(applicationContext, bundle)
            Log.i(
                AdbImport.TAG,
                // sorted: JSON field order is not stable across devices
                "RESULT APPLIED fields=" + applied.sorted().joinToString(",").ifEmpty { "-" },
            )
            for (t in tests) {
                Log.i(AdbImport.TAG, "TEST ${t.section} ${if (t.ok) "ok" else "fail"}")
            }
            showApplied(applied, tests)
        }
    }

    // ------------------------------------------------------------------
    // UI (plain views: no theme or Compose dependency for a screen an
    // agent reads through a dump).

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun line(text: String, bold: Boolean = false): TextView {
        val v = TextView(this)
        v.text = text
        v.textSize = if (bold) 18f else 14f
        if (bold) v.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        v.setPadding(0, dp(6), 0, dp(6))
        return v
    }

    private fun root(): LinearLayout {
        val scroll = ScrollView(this)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(20), dp(24), dp(20), dp(24))
        scroll.addView(col)
        setContentView(
            scroll,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        return col
    }

    private fun summaryLines(bundle: ImportBundle): Pair<String?, String?> {
        val bySection = bundle.fields.keys.groupBy { SettingsImport.FIELD_SECTIONS[it] }
        val sections = bySection.keys.filterNotNull()
        val fills = if (sections.isEmpty()) null else "Fills: " + sections.joinToString(", ")
        val skipped = bySection[null]
            ?.takeIf { it.isNotEmpty() }
            ?.let { "Not used by this app: " + it.joinToString(", ") }
        return fills to skipped
    }

    // ------------------------------------------------------------------
    // screens

    private fun showRejected(gate: AdbImport.Gate.Refused) {
        val col = root()
        col.addView(line("ADB settings import", bold = true))
        col.addView(line("Refused (${gate.reason})."))
        col.addView(line(gate.detail))
        val close = Button(this)
        close.text = "Close"
        close.setOnClickListener { finish() }
        col.addView(close)
    }

    private fun showConfirm(bundle: ImportBundle) {
        val col = root()
        col.addView(line("ADB settings import", bold = true))
        col.addView(
            line(
                "A settings bundle arrived over adb. You approve what it " +
                    "changes before anything is written."
            )
        )
        val (fills, skipped) = summaryLines(bundle)
        fills?.let { col.addView(line(it)) }
        skipped?.let { col.addView(line(it)) }

        val grant = CheckBox(this)
        grant.text = "Allow future ADB imports without asking"
        col.addView(grant)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        val import = Button(this)
        import.text = "Import"
        import.setOnClickListener {
            if (grant.isChecked) AdbImport.setApproved(this, true)
            applyAndProbe(bundle)
        }
        row.addView(import)
        val cancel = Button(this)
        cancel.text = "Cancel"
        cancel.setOnClickListener {
            Log.w(AdbImport.TAG, "RESULT REJECTED reason=cancelled")
            finish()
        }
        row.addView(cancel)
        col.addView(row)
    }

    private fun showApplied(applied: List<String>, tests: List<ImportSectionResult>) {
        val col = root()
        col.addView(line("ADB settings import", bold = true))
        col.addView(line("Imported: " + applied.sorted().joinToString(", ").ifEmpty { "no fields" }))
        if (tests.isEmpty()) {
            col.addView(line("No connection sections were filled, so nothing was probed."))
        }
        for (t in tests) col.addView(line("${t.section}: ${t.detail}"))
    }
}
