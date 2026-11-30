package app.teadroid.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

@Serializable
private data class GhAsset(
    val name: String = "",
    val size: Long = 0,
    @SerialName("browser_download_url") val url: String = "",
)

@Serializable
private data class GhRelease(
    @SerialName("tag_name") val tag: String = "",
    val name: String = "",
    val body: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GhAsset> = emptyList(),
)

data class UpdateInfo(
    val version: String,
    val title: String,
    val notes: String,
    val apkUrl: String,
    val size: Long,
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(val info: UpdateInfo, val progress: Float) : UpdateState
    data class Ready(val info: UpdateInfo, val file: File) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/**
 * Checks GitHub Releases for a newer TeaDroid build, downloads the APK and hands it to the
 * system installer. Uses its own HTTP client so the Gitea access token is never sent to GitHub.
 */
class Updater(private val context: Context) {
    companion object {
        const val REPO = "colebolebole/TeaDroid"
        private const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
    }

    private val prefs = context.getSharedPreferences("teadroid_updates", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    var state by mutableStateOf<UpdateState>(UpdateState.Idle)
        private set

    /** Set once the available-update prompt has been shown (or dismissed) this session. */
    var promptDismissed by mutableStateOf(false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Fire-and-forget variants that survive screen changes. */
    fun checkAsync(force: Boolean) { scope.launch { check(force) } }
    fun downloadAsync(info: UpdateInfo) { scope.launch { download(info) } }

    val currentVersion: String =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "0"

    /** Checks at most every few hours unless [force]d; the first call after a cold start still goes through. */
    suspend fun check(force: Boolean) {
        val busy = state is UpdateState.Checking || state is UpdateState.Downloading
        if (busy) return
        val last = prefs.getLong("last_check", 0)
        if (!force && System.currentTimeMillis() - last < CHECK_INTERVAL_MS && state !is UpdateState.Idle) return
        state = UpdateState.Checking
        state = try {
            val releases = fetchReleases()
            prefs.edit().putLong("last_check", System.currentTimeMillis()).apply()
            val best = releases
                .filter { !it.draft && it.assets.any { a -> a.name.endsWith(".apk") } }
                .maxWithOrNull { a, b -> compareVersions(a.tag, b.tag) }
            if (best != null && compareVersions(best.tag, currentVersion) > 0) {
                val apk = best.assets.first { it.name.endsWith(".apk") }
                UpdateState.Available(
                    UpdateInfo(best.tag.removePrefix("v"), best.name.ifBlank { best.tag }, best.body, apk.url, apk.size),
                )
            } else {
                UpdateState.UpToDate
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            UpdateState.Failed(e.message ?: "Couldn't check for updates")
        }
    }

    private suspend fun fetchReleases(): List<GhRelease> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("https://api.github.com/repos/$REPO/releases?per_page=15")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "TeaDroid-Updater")
            .build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("GitHub returned HTTP ${r.code}")
            json.decodeFromString(ListSerializer(GhRelease.serializer()), r.body.string())
        }
    }

    suspend fun download(info: UpdateInfo) {
        if (state is UpdateState.Downloading) return
        state = UpdateState.Downloading(info, 0f)
        state = try {
            val file = withContext(Dispatchers.IO) { downloadTo(info) }
            UpdateState.Ready(info, file)
        } catch (e: CancellationException) {
            state = UpdateState.Available(info)
            throw e
        } catch (e: Exception) {
            UpdateState.Failed(e.message ?: "Download failed")
        }
    }

    private fun downloadTo(info: UpdateInfo): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "TeaDroid-${info.version}.apk")
        val req = Request.Builder().url(info.apkUrl).header("User-Agent", "TeaDroid-Updater").build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("Download failed (HTTP ${r.code})")
            val total = r.body.contentLength().takeIf { it > 0 } ?: info.size
            r.body.byteStream().use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var read: Int
                    var done = 0L
                    var lastReport = 0L
                    while (input.read(buf).also { read = it } >= 0) {
                        output.write(buf, 0, read)
                        done += read
                        val now = System.currentTimeMillis()
                        if (total > 0 && now - lastReport > 120) {
                            lastReport = now
                            state = UpdateState.Downloading(info, (done.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }
        // Sanity check: it must be an APK for this very app (Android also verifies the signature on install).
        val archive = context.packageManager.getPackageArchiveInfo(out.absolutePath, 0)
        if (archive == null || archive.packageName != context.packageName) {
            out.delete()
            error("The downloaded file isn't a valid TeaDroid update")
        }
        return out
    }

    /** Opens the system installer, or the "allow installs from this app" screen first if needed. */
    fun install(file: File): Boolean {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !pm.canRequestPackageInstalls()) {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        return true
    }

    fun reset() {
        state = UpdateState.Idle
    }
}

/** Compares "v0.1.3-alpha"-style versions by their numeric parts. */
fun compareVersions(a: String, b: String): Int {
    fun parts(v: String) = Regex("""\d+""").findAll(v.substringBefore('-')).map { it.value.toIntOrNull() ?: 0 }.toList()
    val pa = parts(a)
    val pb = parts(b)
    for (i in 0 until maxOf(pa.size, pb.size)) {
        val c = (pa.getOrElse(i) { 0 }).compareTo(pb.getOrElse(i) { 0 })
        if (c != 0) return c
    }
    return 0
}
