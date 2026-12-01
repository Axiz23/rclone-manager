package app.rclonemgr

import android.content.Context
import android.text.format.Formatter
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Runs a backup job. The engine (folder walk, comparison with the server listing, parallel uploads, sync deletes,
 * include/exclude filters, retries and the job log) is in the Rust core.
 *
 * A locked remote is opened first with the PIN that was saved when it was last unlocked in the app ([PinVault]), and
 * locked again afterwards unless it was already open.
 *
 * Exit codes: 0 ok, 1 some files failed, 130 cancelled, -1 failed with an exception, -3 server not configured,
 * -4 source folder not readable, [PIN_NEEDED] the remote is locked and no (valid) PIN is saved.
 */
object BackupRunner {
    /** Cancel tag: `Api.cancel(TAG)` stops the running backup. */
    const val TAG = "backup"
    const val PIN_NEEDED = -5

    /** Blocks until the job finishes. [onLine] receives a short progress text (called from a core thread). */
    fun run(ctx: Context, job: Job, onLine: (String) -> Unit): Int {
        Api.init(ctx)
        val server = Prefs.serverUrl(ctx)
        var openedByUs = false
        try {
            // Offline: skip the check, the run itself reports the connection problem as before.
            val info = try { Api.remoteInfo() } catch (_: Exception) { null }
            if (info != null && job.remote in info.locked && job.remote !in info.unlocked) {
                val pin = PinVault.get(ctx, server, job.remote)
                    ?: return refused(job, "Remote \"${job.remote}\" is locked and no PIN is saved. Open it once in the app and enter the PIN.")
                try {
                    Api.unlock(ctx, job.remote, pin)
                    openedByUs = true
                } catch (e: ApiException) {
                    when (e.status) {
                        403 -> {
                            PinVault.forget(ctx, server, job.remote)   // do not keep trying a PIN the server rejects
                            return refused(job, "The saved PIN was rejected and removed. Open the remote in the app and enter the PIN again.")
                        }
                        429 -> return refused(job, "Too many PIN attempts on this remote. Try again later.")
                    }
                } catch (_: Exception) {
                    // not a PIN problem (network ...): carry on, the run reports its own errors
                }
            }
            val listener = object : CoreListener() {
                override fun onBackup(uploaded: Long, failed: Long, bytes: Long) {
                    onLine("$uploaded uploaded · $failed failed · ${Formatter.formatShortFileSize(ctx, bytes)}")
                }
            }
            return (Core.run("backup.run", job.toJson(), listener) as? Number)?.toInt() ?: -1
        } finally {
            if (openedByUs) try { Api.lockRemote(job.remote) } catch (_: Exception) { }
        }
    }

    /** Writes the reason to the job log (the core writes it for runs that start) and returns [PIN_NEEDED]. */
    private fun refused(job: Job, why: String): Int {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        try {
            Core.run(
                "joblog.append",
                Core.args("id" to job.id, "lines" to JSONArray(listOf("=== $ts | exit=$PIN_NEEDED ===", "${job.source} -> ${job.dest()} (${if (job.sync) "sync" else "copy"})", why)))
            )
        } catch (_: Exception) { }
        ClientLog.w("Backup", "${job.name}: $why")
        return PIN_NEEDED
    }
}
