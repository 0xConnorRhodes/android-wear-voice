package com.connor.wearvoice.data

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Process
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * ADB settings import: the same settings bundle the in-app import
 * takes, delivered straight to the app over adb, so a script or agent
 * can bootstrap a device without touching the screen. Two exported
 * surfaces (explicit component only — no intent filters):
 *
 *  - `.AdbImportProvider`, driven with `adb shell content call --uri
 *    content://__PKG__.adbimport --method import --arg '<blob json>'`.
 *    A provider call carries the sender's Binder uid, so the provider
 *    can VERIFY the caller: only the adb shell (2000) or root (0)
 *    gets anything, every other app is refused outright. With the
 *    one-time grant on, this is the silent path: apply + probe with
 *    no screen and no tap; the outcome comes back as the call's
 *    result bundle (and to logcat). Without the grant it refuses with
 *    reason=needs_grant.
 *  - `.AdbImportActivity`, driven with `adb shell am start --es
 *    content '<blob json>'`. The screen twin of the in-app import:
 *    field-names-only summary, one approval tap (plus the "Allow
 *    future ADB imports" checkbox that arms the grant), raw results.
 *    An activity cannot verify who started it (the launching uid is
 *    only reliably visible to the system, not the launched app), so
 *    this surface NEVER applies silently — the tap is the gate.
 *
 * Security model (README, "Settings import over ADB"):
 *
 *  - The silent path needs BOTH a verified adb caller (provider) and
 *    the one-time grant ("Allow future ADB imports without asking",
 *    flipped on the activity's approval screen or toggled in the
 *    import section). Revoke any time; the silent path is refused
 *    until it is armed again.
 *  - The tap path writes nothing until the Import button; a refused
 *    blob (another app's id, malformed, no known fields) shows its
 *    raw reason and writes nothing.
 *  - Secrets never reach the screen or the log: summaries name
 *    fields, results name sections plus the raw probe outcome the
 *    section's own Test connection button would show. A malformed
 *    file's error is shown raw on screen (it may quote the file) but
 *    the logcat line carries the reason only.
 *
 * Result over adb: the provider call's result bundle
 * (result=applied|rejected, reason=…, fields=… sorted,
 * test.<section>=ok|fail) and logcat, tag AdbSettingsImport, lines
 * "RESULT APPLIED fields=a,b" / "TEST <section> ok|fail" /
 * "RESULT REJECTED reason=...". After the command,
 * `adb logcat -d -s AdbSettingsImport` reads them back.
 */
typealias ImportBundle = com.connor.wearvoice.ImportBundle
typealias WrongAppException = com.connor.wearvoice.WrongAppException
typealias InvalidBundleException = com.connor.wearvoice.InvalidBundleException
internal val SettingsImport = com.connor.wearvoice.SettingsImport

object AdbImport {

    const val TAG = "AdbSettingsImport"
    const val EXTRA_CONTENT = "content"
    const val EXTRA_PATH = "path"

    /** Dedicated prefs file: the grant lives outside the settings
     *  store, so granting or revoking never touches connection
     *  values, and a settings import can never grant itself. */
    private const val PREFS_FILE = "adb_import"
    private const val KEY_APPROVED = "approved"

    /** The one-time grant: the verified adb provider may import
     *  without any screen. Revoking (import section, or the activity's
     *  checkbox) returns the app to the tap path. */
    fun approved(context: Context): Boolean =
        context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            .getBoolean(KEY_APPROVED, false)

    fun setApproved(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_APPROVED, value).commit()
    }

    /** The uids an adb-driven call carries: the shell, or root when
     *  the command ran through su. Everything else is refused. */
    fun isAdbCaller(uid: Int): Boolean =
        uid == Process.SHELL_UID || uid == Process.ROOT_UID

    /** What one import attempt does. Pure, so the security legs are
     *  unit tests: a valid blob applies (silently only through the
     *  uid-verified provider with the grant on), another app's blob
     *  is refused by name, a malformed blob is refused, and neither
     *  the grant-less provider nor the untapped activity writes
     *  anything. [fromVerifiedAdb] is true only when the caller's
     *  identity was already checked (the provider's Binder uid). */
    sealed class Gate {
        /** Parse ok; apply now ([silent] when no tap is needed). */
        data class Ready(val bundle: ImportBundle, val silent: Boolean) : Gate()

        /** Parse ok; show the summary and wait for the approval tap. */
        data class Confirm(val bundle: ImportBundle) : Gate()

        /** Refused: nothing was written. [detail] is shown raw on
         *  screen; [logDetail] is safe for logcat (null when the
         *  detail could quote blob contents). */
        data class Refused(
            val reason: String,
            val detail: String,
            val logDetail: String?,
        ) : Gate()
    }

    fun gate(fromVerifiedAdb: Boolean, blobText: String?, approved: Boolean): Gate {
        if (blobText.isNullOrEmpty()) {
            return Gate.Refused(
                "no_blob",
                "No settings blob. Start the activity (or call the provider) " +
                    "with --es content \"$(cat blob.json)\" (or --es path <file>).",
                null,
            )
        }
        val parsed = try {
            SettingsImport.parse(blobText)
        } catch (e: WrongAppException) {
            // The message names app ids only — safe to log.
            val msg = e.message ?: "This settings file is for another app."
            return Gate.Refused("wrong_app", msg, msg)
        } catch (e: InvalidBundleException) {
            // The parse error may quote the file; screen only.
            return Gate.Refused(
                "malformed",
                e.message ?: "Not a settings bundle.",
                null,
            )
        }
        val known = parsed.fields.keys.any { SettingsImport.FIELD_SECTIONS.containsKey(it) }
        if (!known) {
            val msg = "No fields this app uses."
            return Gate.Refused("no_known_fields", msg, msg)
        }
        return when {
            fromVerifiedAdb && approved -> Gate.Ready(parsed, silent = true)
            fromVerifiedAdb -> Gate.Refused(
                "needs_grant",
                "ADB import is not armed. Open this app's import screen and " +
                    "approve once with \"Allow future ADB imports without " +
                    "asking\", or use am start on .AdbImportActivity to tap " +
                    "the approval there.",
                null,
            )
            else -> Gate.Confirm(parsed)
        }
    }
}

/**
 * The per-app half of the ADB import: the store the settings page
 * writes, plus apply + the per-section probes (the exact calls the
 * import section makes after its approval tap). Both ADB surfaces go
 * through this, so the ADB paths can never drift from the in-app
 * import's writes and probes.
 */
// The per-app half: the AdbImportApplier object (declared by the
// app config below) carries the store accessor and apply+probe.
/** One post-import probe outcome, shown verbatim (this app's import
 *  screen shows the raw probe string; the ADB surfaces use the
 *  estate-standard shape). */
data class ImportSectionResult(
    val section: String,
    val ok: Boolean,
    val detail: String,
)

object AdbImportApplier {

    /** The store is ServerPrefs (context-static reads/writes). */
    fun store(context: Context): Context = context

    /** Applies and probes. probe=false skips the connection probes
     *  (unit tests: no network); the ADB surfaces always probe. */
    suspend fun applyAndProbe(
        context: Context,
        bundle: com.connor.wearvoice.data.ImportBundle,
        probe: Boolean = true,
    ): Pair<List<String>, List<ImportSectionResult>> {
        val applied = com.connor.wearvoice.SettingsImport.apply(bundle, context)
        val tests = if (probe) {
            val url = com.connor.wearvoice.ServerPrefs.savedBaseUrl(context).orEmpty().trim().trimEnd('/')
            val tok = com.connor.wearvoice.ServerPrefs.load(context)?.second.orEmpty()
            val detail = if (url.isBlank() || tok.isBlank()) {
                "Failed: server URL and token are both needed."
            } else {
                withContext(Dispatchers.IO) {
                    try {
                        val conn = (java.net.URL("$url/wear/voice").openConnection() as java.net.HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = 10_000
                            readTimeout = 10_000
                            setRequestProperty("x-wear-token", tok)
                        }
                        val code = conn.responseCode
                        conn.disconnect()
                        "HTTP $code from $url/wear/voice"
                    } catch (e: Exception) {
                        "Failed: ${e.message ?: e.javaClass.simpleName}"
                    }
                }
            }
            listOf(ImportSectionResult("Upload server", detail.startsWith("HTTP 2"), detail))
        } else emptyList()
        return applied to tests
    }
}
