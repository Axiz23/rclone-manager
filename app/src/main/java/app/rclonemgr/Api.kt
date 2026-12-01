package app.rclonemgr

import android.content.Context
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Kotlin face of the server API client, which lives in the Rust core. HOW it talks (paths, methods, auth, field
 * names) comes from the adapter profile, which can be edited in the app at runtime.
 * Every call blocks: use it from a worker thread.
 */
object Api {
    private lateinit var app: Context

    /** Applies the saved server settings to the core. Cheap; called whenever a screen or service starts. */
    fun init(ctx: Context) {
        app = ctx.applicationContext
        Core.ensureInit(app)
        ClientLog.init(app)
        Core.run(
            "configure",
            Core.args(
                "url" to Prefs.serverUrl(app),
                "token" to Prefs.token(app),
                "adapter" to normalized(Prefs.adapter(app)),
                "maxUpload" to Prefs.maxUpload(app),
                "tz" to Core.tzSeconds()
            )
        )
    }

    /**
     * The core parses strict JSON, while the editor has always accepted org.json's lenient syntax. Re-serialising
     * here keeps every adapter that was saved before still valid.
     */
    private fun normalized(text: String?): String? = try {
        text?.let { JSONObject(it).toString() }
    } catch (_: JSONException) {
        null
    }

    fun configured(): Boolean = Core.bool("configured")

    fun adapterJson(): String = (Core.run("adapter.info") as JSONObject).getString("json")

    fun adapterName(): String = (Core.run("adapter.info") as JSONObject).getString("name")

    /** Validates and stores a new adapter profile (null restores the default); applies immediately. */
    fun setAdapter(ctx: Context, text: String?) {
        val json = try {
            text?.let { JSONObject(it).toString() }
        } catch (e: JSONException) {
            throw AdapterException("Invalid JSON: ${e.message}")
        }
        Core.run("adapter.set", Core.args("text" to json))
        Prefs.setAdapter(ctx.applicationContext, text)
    }

    /** Saves URL + token only if the server answers the settings endpoint with them. */
    fun tryConfigure(ctx: Context, url: String, tok: String): JSONObject {
        val r = Core.run("server.connect", Core.args("url" to url, "token" to tok)) as JSONObject
        Prefs.setServer(ctx, url.trim().trimEnd('/'), tok.trim())
        Prefs.setMaxUpload(ctx, r.optLong("maxUpload", 0L))
        Prefs.setRemotes(ctx, strings(r.optJSONArray("remotes")))
        Prefs.setLockedRemotes(ctx, strings(r.optJSONArray("locked")))
        return r
    }

    private fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else List(a.length()) { a.getString(it) }

    /** Remote names with their lock state. */
    class RemoteInfo(val remotes: List<String>, val locked: List<String>, val unlocked: List<String>)

    fun remoteInfo(): RemoteInfo {
        val o = Core.run("remotes") as JSONObject
        return RemoteInfo(strings(o.optJSONArray("remotes")), strings(o.optJSONArray("locked")), strings(o.optJSONArray("unlocked")))
    }

    fun remotes(): List<String> = remoteInfo().remotes

    /**
     * Opens a locked remote with its PIN. The idle time comes from Settings (0 = until the app restarts). The session
     * lives in the core's memory only. Wrong PIN -> ApiException 403, too many attempts -> 429.
     */
    fun unlock(ctx: Context, remote: String, pin: String) {
        Core.run("session.unlock", Core.args("remote" to remote, "pin" to pin, "ttl" to Prefs.lockMinutes(ctx) * 60L))
    }

    /** Locks one remote again (the others stay as they are). */
    fun lockRemote(remote: String) {
        Core.run("session.lock", Core.args("remote" to remote))
    }

    /** Locks every remote again. Transfers that are already running are not interrupted. */
    fun lockAll() {
        Core.run("session.lock", Core.args("remote" to null))
    }

    /** The server answered 423: the remote is locked (or its session expired). */
    fun isLocked(e: Exception) = e is ApiException && e.status == 423

    /** Folder listing; the core also writes it to the disk cache. */
    fun list(remote: String, path: String): List<Entry> =
        entries(Core.array("list", Core.args("remote" to remote, "path" to path)))

    /** Parses the core's entry format ({n, s, d, m}), which is also the disk-cache format. */
    fun entries(a: JSONArray): List<Entry> = List(a.length()) {
        val o = a.getJSONObject(it)
        Entry(o.getString("n"), o.getLong("s"), o.getBoolean("d"), o.getLong("m"))
    }

    /** URL for players; auth is added by [playerClient] (header) or is part of the URL (query auth). */
    fun streamUrl(remote: String, path: String, e: Entry? = null): String =
        Core.string("streamUrl", Core.args("remote" to remote, "path" to path, "size" to e?.size, "modified" to e?.modified))
            ?: throw IOException("No stream URL")

    /** [size] and [modified] (ms) of the file, when known, let the server use its block cache without a backend lookup. */
    fun download(remote: String, path: String, dest: File, tag: Any, size: Long = -1, modified: Long = 0, cb: ((Long) -> Unit)? = null) {
        Core.run(
            "download",
            Core.args("remote" to remote, "path" to path, "dest" to dest.path, "tag" to tag.toString(), "size" to size, "modified" to modified),
            object : CoreListener() {
                override fun onBytes(n: Long) { cb?.invoke(n) }
            }
        )
    }

    /** Aborts every call currently running under [tag]. */
    fun cancel(tag: Any) {
        Core.run("cancel", Core.args("tag" to tag.toString()))
    }

    fun isCanceled(e: Exception) = e is IOException && e.message == "Canceled"

    // ------------------------------------------------------------------ video player

    private var playerSig = ""
    private var playerRef: OkHttpClient? = null

    /**
     * HTTP client for Media3, which needs its own data source. It sends the same headers (adapter headers + auth)
     * and uses the same timeouts as the core, so the server sees identical requests. Rebuilt when they change.
     */
    @Synchronized
    fun playerClient(): OkHttpClient {
        val cfg = Core.run("player") as JSONObject
        val sig = cfg.toString()
        playerRef?.let { if (sig == playerSig) return it }
        val h = cfg.getJSONObject("headers")
        val headers = h.keys().asSequence().associateWith { h.getString(it) }
        return OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 16 })
            .connectTimeout(cfg.getLong("connect"), TimeUnit.SECONDS)
            .readTimeout(cfg.getLong("read"), TimeUnit.SECONDS)
            .writeTimeout(cfg.getLong("write"), TimeUnit.SECONDS)
            .addInterceptor(Interceptor { chain ->
                val b = chain.request().newBuilder()
                for ((k, v) in headers) b.header(k, v)
                chain.proceed(b.build())
            })
            .build()
            .also { playerRef = it; playerSig = sig }
    }
}

/** Remote names, cached in prefs so the drawer is instant and works offline. */
object Remotes {
    /** Locked remotes that the current session has open (from the last refresh / unlock). */
    @Volatile var unlocked: Set<String> = emptySet()
        private set

    fun cached(ctx: Context): List<String> = Prefs.remotes(ctx)
    fun isLocked(ctx: Context, remote: String) = remote in Prefs.lockedRemotes(ctx)
    fun isOpen(remote: String) = remote in unlocked
    fun markOpen(remote: String) { unlocked = unlocked + remote }
    fun markClosed(remote: String) { unlocked = unlocked - remote }
    fun clearOpen() { unlocked = emptySet() }

    fun refresh(ctx: Context, done: (List<String>?) -> Unit) {
        Api.init(ctx)
        if (!Api.configured()) { done(null); return }
        val app = ctx.applicationContext
        Thread {
            val info = try { Api.remoteInfo() } catch (_: Exception) { null }
            if (info != null) {
                Prefs.setRemotes(app, info.remotes)
                Prefs.setLockedRemotes(app, info.locked)
                unlocked = info.unlocked.toSet()
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post { done(info?.remotes) }
        }.start()
    }
}
