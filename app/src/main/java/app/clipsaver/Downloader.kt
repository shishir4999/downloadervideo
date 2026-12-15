package app.clipsaver

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

object Downloader {

    private const val TAG = "ClipSaver"

    /** A link lookup that takes longer than this is stopped and reported. */
    private const val FETCH_TIMEOUT_MS = 45_000L

    /** YouTube download links stop working after a few hours, so older saved answers are not reused. */
    private const val INFO_MAX_AGE_MS = 5L * 60 * 60 * 1000

    private val SKIP_EXT = setOf(
        "part", "ytdl", "json", "temp", "tmp", "jpg", "jpeg", "png", "webp",
        "vtt", "srt", "description",
    )

    /** Runs the blocking yt-dlp call, so a timeout or Cancel can stop waiting and kill the process. */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** How many link lookups are running right now. The engine waits for 0 before it auto-updates. */
    val activeFetches = AtomicInteger(0)

    // ---------------------------------------------------------------- info

    /**
     * Asks yt-dlp about the link and turns the answer into the list of choices.
     * Answers are kept for 10 minutes, so pasting the same link again is instant.
     */
    suspend fun fetchInfo(context: Context, url: String): VideoDetails {
        InfoCache.get(url)?.let {
            Log.d(TAG, "fetchInfo: answered from cache")
            return it
        }
        activeFetches.incrementAndGet()
        try {
            return fetchInfoFromSite(context, url)
        } finally {
            activeFetches.decrementAndGet()
        }
    }

    private suspend fun fetchInfoFromSite(context: Context, url: String): VideoDetails {
        val started = SystemClock.elapsedRealtime()

        val request = YoutubeDLRequest(url)
        request.addOption("--dump-single-json")
        request.addOption("--no-playlist")
        request.addOption("--no-warnings")
        request.addOption("--skip-download")
        request.addOption("--socket-timeout", "20")

        val processId = "info-" + UUID.randomUUID()
        val worker = ioScope.async {
            YoutubeDL.getInstance().execute(request, processId) { _, _, _ -> }
        }
        val response = try {
            withTimeout(FETCH_TIMEOUT_MS) { worker.await() }
        } catch (e: TimeoutCancellationException) {
            killQuietly(processId)
            throw IOException(context.getString(R.string.error_timeout))
        } catch (e: CancellationException) {
            killQuietly(processId)
            throw e
        }
        val ytDlpMs = SystemClock.elapsedRealtime() - started

        return withContext(Dispatchers.IO) {
            val raw = response.out
            val start = raw.indexOf('{')
            if (start < 0) throw IOException("The site returned no data")
            val text = raw.substring(start)
            val infoFile = saveInfoFile(context, text)
            val details = parse(context, url, JSONObject(text), infoFile?.absolutePath)
            InfoCache.put(url, details)
            Log.d(
                TAG,
                "fetchInfo: yt-dlp $ytDlpMs ms, parse ${SystemClock.elapsedRealtime() - started - ytDlpMs} ms",
            )
            details
        }
    }

    private fun parse(context: Context, url: String, json: JSONObject, infoJsonPath: String?): VideoDetails {
        val formatArray = json.optJSONArray("formats")
        if ((formatArray == null || formatArray.length() == 0) && json.has("entries")) {
            throw IOException(context.getString(R.string.error_playlist))
        }

        val items = (0 until (formatArray?.length() ?: 0)).mapNotNull { formatArray?.optJSONObject(it) }
        val bestAudioSize = items
            .filter { !it.hasVideo() && it.hasAudio() }
            .maxOfOrNull { it.sizeBytes() } ?: 0L

        val byHeight = items.filter { it.hasVideo() }.groupBy { it.heightPx() }
        val videoOptions = byHeight.keys.sortedDescending().map { h ->
            val group = byHeight.getValue(h)
            val videoSize = group.maxOf { it.sizeBytes() }
            val hasMuxedAudio = group.any { it.hasAudio() }
            val estimate = if (videoSize > 0) videoSize + (if (hasMuxedAudio) 0L else bestAudioSize) else 0L
            val container = if (h > 1080) "MP4/MKV" else "MP4"
            DownloadOption(
                id = "v$h",
                label = "${h}p",
                detail = if (estimate > 0) "$container · ${formatSize(estimate)}" else container,
                isAudio = false,
                args = listOf(
                    "-f" to "bv*[height<=$h][vcodec^=avc1]+ba[ext=m4a]/bv*[height<=$h]+ba/b[height<=$h]/b",
                    "--merge-output-format" to "mp4/mkv",
                ),
            )
        }.ifEmpty {
            // Some sites give no resolution info: offer a single "best" choice.
            listOf(
                DownloadOption(
                    id = "best",
                    label = context.getString(R.string.opt_best),
                    detail = "MP4",
                    isAudio = false,
                    args = listOf(
                        "-f" to "bv*+ba/b",
                        "--merge-output-format" to "mp4/mkv",
                    ),
                ),
            )
        }

        val audioOptions = listOf(
            DownloadOption(
                id = "mp3_high",
                label = context.getString(R.string.opt_mp3_high),
                detail = "",
                isAudio = true,
                args = listOf(
                    "-f" to "ba/b",
                    "-x" to null,
                    "--audio-format" to "mp3",
                    "--audio-quality" to "0",
                ),
            ),
            DownloadOption(
                id = "mp3_128",
                label = context.getString(R.string.opt_mp3_128),
                detail = "",
                isAudio = true,
                args = listOf(
                    "-f" to "ba/b",
                    "-x" to null,
                    "--audio-format" to "mp3",
                    "--audio-quality" to "128K",
                ),
            ),
            DownloadOption(
                id = "m4a",
                label = context.getString(R.string.opt_m4a),
                detail = "",
                isAudio = true,
                args = listOf(
                    "-f" to "ba[ext=m4a]/ba/b",
                    "-x" to null,
                    "--audio-format" to "m4a",
                ),
            ),
        )

        return VideoDetails(
            url = url,
            title = json.str("title") ?: url,
            thumbnail = json.str("thumbnail"),
            uploader = json.str("uploader") ?: json.str("channel"),
            durationSec = json.num("duration"),
            videoOptions = videoOptions,
            audioOptions = audioOptions,
            infoJsonPath = infoJsonPath,
        )
    }

    // ------------------------------------------------------------ download

    /**
     * Downloads one job into a private temp folder, then copies the finished file
     * into the public Downloads/ClipSaver folder. Returns the saved file's Uri.
     *
     * When the link lookup saved its answer, yt-dlp reads that file instead of looking the
     * video up again, which removes a second wait before the download starts. If that fails
     * (for example the saved links have expired) it falls back to a normal download.
     */
    suspend fun download(context: Context, job: DownloadJob, onProgress: () -> Unit): Uri =
        withContext(Dispatchers.IO) {
            val base = context.getExternalFilesDir(null) ?: context.cacheDir
            val tmpDir = File(base, "tmp/${job.id}")
            tmpDir.mkdirs()
            try {
                val infoPath = job.infoJsonPath?.takeIf { isUsableInfoFile(it) }

                fun run(request: YoutubeDLRequest) {
                    YoutubeDL.getInstance().execute(request, job.id) { progress, eta, _ ->
                        Downloads.modify(job.id) {
                            it.copy(
                                progress = (progress.toFloat() / 100f).coerceIn(0f, 1f),
                                etaSeconds = eta.toLong(),
                            )
                        }
                        onProgress()
                    }
                }

                try {
                    run(buildDownloadRequest(job, tmpDir, infoPath))
                } catch (t: Throwable) {
                    val cancelled = Downloads.get(job.id)?.status == JobStatus.CANCELLED
                    if (infoPath == null || cancelled) throw t
                    Log.w(TAG, "download with saved info failed, retrying from the link: ${t.message}")
                    tmpDir.listFiles()?.forEach { it.deleteRecursively() }
                    run(buildDownloadRequest(job, tmpDir, null))
                }

                val result = tmpDir.listFiles()
                    ?.filter { it.isFile && it.extension.lowercase(Locale.ROOT) !in SKIP_EXT }
                    ?.maxByOrNull { it.length() }
                    ?: throw IOException("yt-dlp finished but no file was produced")
                saveToDownloads(context, result)
            } finally {
                tmpDir.deleteRecursively()
            }
        }

    private fun buildDownloadRequest(job: DownloadJob, tmpDir: File, infoPath: String?): YoutubeDLRequest {
        val request = YoutubeDLRequest(job.url)
        request.addOption("--no-playlist")
        request.addOption("--no-mtime")
        request.addOption("-N", "4")
        request.addOption("-o", "${tmpDir.absolutePath}/%(title).80s [%(id)s].%(ext)s")
        if (infoPath != null) request.addOption("--load-info-json", infoPath)
        for ((flag, value) in job.option.args) {
            if (value == null) request.addOption(flag) else request.addOption(flag, value)
        }
        return request
    }

    private fun saveToDownloads(context: Context, file: File): Uri {
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT))
            ?: "application/octet-stream"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ClipSaver")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create the file in Downloads")
        try {
            val out = resolver.openOutputStream(uri)
                ?: throw IOException("Could not open the file for writing")
            out.use { stream -> file.inputStream().use { it.copyTo(stream) } }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
        return uri
    }

    // ------------------------------------------------------------- helpers

    private fun killQuietly(processId: String) {
        try {
            YoutubeDL.getInstance().destroyProcessById(processId)
        } catch (_: Throwable) {
        }
    }

    /** Saves yt-dlp's full answer to the cache folder and removes old ones. Best effort. */
    private fun saveInfoFile(context: Context, text: String): File? = try {
        val dir = File(context.cacheDir, "info").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - INFO_MAX_AGE_MS
        dir.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        File(dir, "${UUID.randomUUID()}.json").also { it.writeText(text) }
    } catch (t: Throwable) {
        Log.w(TAG, "could not save the info file: ${t.message}")
        null
    }

    private fun isUsableInfoFile(path: String): Boolean {
        val file = File(path)
        return file.isFile && System.currentTimeMillis() - file.lastModified() < INFO_MAX_AGE_MS
    }

    fun formatSize(bytes: Long): String {
        val mb = maxOf(1.0, bytes / (1024.0 * 1024.0))
        return if (mb >= 1024) String.format(Locale.US, "~%.1f GB", mb / 1024.0)
        else String.format(Locale.US, "~%.0f MB", mb)
    }

    private fun JSONObject.str(key: String): String? =
        if (isNull(key)) null else optString(key, "").takeIf { it.isNotBlank() && it != "null" }

    private fun JSONObject.num(key: String): Long =
        if (isNull(key)) 0L else optLong(key, 0L)

    private fun JSONObject.heightPx(): Int = num("height").toInt()

    private fun JSONObject.hasVideo(): Boolean = heightPx() > 0 && str("vcodec") != "none"

    private fun JSONObject.hasAudio(): Boolean {
        val codec = str("acodec")
        return codec != null && codec != "none"
    }

    private fun JSONObject.sizeBytes(): Long {
        val exact = num("filesize")
        return if (exact > 0) exact else num("filesize_approx")
    }
}

/** The last few link lookups, kept for 10 minutes so the same link does not wait twice. */
private object InfoCache {
    private const val TTL_MS = 10L * 60 * 1000
    private const val MAX_ENTRIES = 8

    private class Entry(val savedAt: Long, val details: VideoDetails)

    private val map = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    fun get(url: String): VideoDetails? {
        val entry = map[url] ?: return null
        val fresh = SystemClock.elapsedRealtime() - entry.savedAt < TTL_MS
        val fileThere = entry.details.infoJsonPath?.let { File(it).isFile } ?: true
        if (!fresh || !fileThere) {
            map.remove(url)
            return null
        }
        return entry.details
    }

    @Synchronized
    fun put(url: String, details: VideoDetails) {
        map[url] = Entry(SystemClock.elapsedRealtime(), details)
    }
}
