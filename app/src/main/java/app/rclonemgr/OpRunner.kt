package app.rclonemgr

import android.app.Activity
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs a file operation on a worker thread with a progress dialog. The dialog shows a bar, how many files are done,
 * the transfer speed and the bytes; whatever the operation cannot know is simply left out. Cancel aborts the
 * operation (for copies between remotes that also stops the job on the server).
 */
object OpRunner {
    fun run(
        a: Activity,
        title: String,
        work: (AtomicBoolean, (OpProgress) -> Unit) -> Unit,
        done: (String?) -> Unit
    ) {
        val cancel = AtomicBoolean(false)
        val view = LayoutInflater.from(a).inflate(R.layout.dialog_progress, null)
        val bar = view.findViewById<LinearProgressIndicator>(R.id.bar)
        val row = view.findViewById<View>(R.id.row)
        val filesTv = view.findViewById<TextView>(R.id.files)
        val speedTv = view.findViewById<TextView>(R.id.speed)
        val bytesTv = view.findViewById<TextView>(R.id.bytes)
        val dlg = MaterialAlertDialogBuilder(a)
            .setTitle(title)
            .setView(view)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> cancel.set(true); Api.cancel(Ops.TAG) }
            .show()

        fun render(p: OpProgress) {
            // files and speed share one line; the line disappears when there is nothing to say
            filesTv.text = if (p.filesTotal > 0) "${p.filesDone} / ${p.filesTotal} ${if (p.filesTotal == 1L) "file" else "files"}" else ""
            speedTv.text = if (p.speed > 0) Formatter.formatShortFileSize(a, p.speed) + "/s" else ""
            row.visibility = if (filesTv.text.isEmpty() && speedTv.text.isEmpty()) View.GONE else View.VISIBLE
            bytesTv.text = when {
                p.total > 0 -> Formatter.formatShortFileSize(a, p.done) + " of " + Formatter.formatShortFileSize(a, p.total)
                p.done > 0 -> Formatter.formatShortFileSize(a, p.done)
                else -> "Working…"
            }
            // the bar follows bytes, or files when the bytes are not known; otherwise it keeps moving
            val fraction = when {
                p.total > 0 -> p.done.toDouble() / p.total
                p.filesTotal > 0 -> p.filesDone.toDouble() / p.filesTotal
                else -> -1.0
            }
            if (fraction < 0) {
                if (!bar.isIndeterminate) bar.isIndeterminate = true
            } else {
                if (bar.isIndeterminate) bar.isIndeterminate = false
                bar.setProgressCompat((fraction.coerceIn(0.0, 1.0) * 1000).toInt(), true)
            }
        }
        bar.max = 1000

        Thread {
            var err: String? = null
            try {
                work(cancel) { p -> a.runOnUiThread { if (!a.isDestroyed && dlg.isShowing) render(p) } }
            } catch (e: Ops.Cancelled) {
                err = "Cancelled"
            } catch (e: Exception) {
                err = if (cancel.get() || Api.isCanceled(e)) "Cancelled" else (e.message ?: "Error")
            }
            if (err != null && err != "Cancelled") ClientLog.w("Ops", "$title failed: $err")
            a.runOnUiThread {
                if (!a.isDestroyed) {
                    if (dlg.isShowing) dlg.dismiss()
                    done(err)
                }
            }
        }.start()
    }
}
