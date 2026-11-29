package app.rclonemgr

import android.app.Activity
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Copy, move and delete for several selected files and folders at once: one progress dialog, the items one after the
 * other. The bar shows the overall position ("2 / 5 items"); the lines below belong to the item being processed.
 * An item that fails does not stop the others; the failures are reported at the end. Cancel stops the whole batch.
 */
object Batch {
    private fun title(verb: String, n: Int) = if (n == 1) "$verb…" else "$verb $n items…"

    private fun fraction(p: OpProgress) = when {
        p.total > 0 -> p.done.toDouble() / p.total
        p.filesTotal > 0 -> p.filesDone.toDouble() / p.filesTotal
        else -> 0.0
    }

    private fun each(
        items: List<Entry>,
        cancel: AtomicBoolean,
        progress: (OpProgress) -> Unit,
        one: (Entry, (OpProgress) -> Unit) -> Unit
    ) {
        var failed = 0
        var firstError = ""
        items.forEachIndexed { i, e ->
            if (cancel.get()) throw Ops.Cancelled()
            val count = "${i + 1} / ${items.size} items"
            fun report(p: OpProgress, part: Double) =
                progress(OpProgress(p.done, p.total, p.filesDone, p.filesTotal, p.speed, e.name, (i + part) / items.size, count))
            report(OpProgress(0, 0, 0, 0, 0), 0.0)
            try {
                one(e) { p -> report(p, fraction(p).coerceIn(0.0, 1.0)) }
            } catch (ex: Ops.Cancelled) {
                throw ex
            } catch (ex: Exception) {
                if (cancel.get() || Api.isCanceled(ex)) throw Ops.Cancelled()
                failed++
                if (firstError.isEmpty()) firstError = "${e.name}: ${ex.message}"
                ClientLog.w("Batch", "${e.name} failed: ${ex.message}")
            }
        }
        if (failed > 0) throw IOException(if (items.size == 1) firstError else "$failed of ${items.size} failed. $firstError")
    }

    /** Copies ([cut] = false) or moves the items from folder [src] into folder [dst]. */
    fun paste(a: Activity, src: Loc, items: List<Entry>, dst: Loc, cut: Boolean, onDone: () -> Unit) {
        OpRunner.run(a, title(if (cut) "Moving" else "Copying", items.size), { c, p ->
            each(items, c, p) { e, pp -> Ops.paste(src, e, dst, cut, c, pp) }
        }) { err ->
            MediaHolder.changed = true
            Toast.makeText(
                a,
                err ?: "${if (cut) "Moved" else "Copied"} ${if (items.size == 1) "1 item" else "${items.size} items"}",
                if (err == null) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
            ).show()
            onDone()   // also after a partial failure: the folder changed
        }
    }

    /** Asks for confirmation, then deletes the items from folder [loc]. */
    fun delete(a: Activity, loc: Loc, items: List<Entry>, onDone: () -> Unit) {
        val folders = items.count { it.isDir }
        val files = items.size - folders
        val what = listOfNotNull(
            if (files > 0) "$files file${if (files == 1) "" else "s"}" else null,
            if (folders > 0) "$folders folder${if (folders == 1) "" else "s"}" else null
        ).joinToString(" and ")
        MaterialAlertDialogBuilder(a)
            .setTitle(if (items.size == 1) "Delete 1 item" else "Delete ${items.size} items")
            .setMessage("Delete $what from ${if (loc.remote == null) "this device" else "the server"}? This cannot be undone.")
            .setPositiveButton("Delete") { _, _ ->
                OpRunner.run(a, title("Deleting", items.size), { c, p ->
                    each(items, c, p) { e, pp -> Ops.delete(loc, e, c, pp) }
                }) { err ->
                    MediaHolder.changed = true
                    if (err != null) Toast.makeText(a, err, Toast.LENGTH_LONG).show()
                    onDone()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
