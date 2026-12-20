package org.schabi.newpipe.player.resolver

import android.content.Context
import android.os.Build
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Gets playable YouTube stream links from yt-dlp.
 * [getStreams] must only be called off the main thread (it waits for yt-dlp).
 */
object YtDlpResolver {
    private const val TAG = "YtDlpResolver"
    private const val INIT_WAIT_SECONDS = 90L
    private const val DEFAULT_MAX_HEIGHT = 1080
    private const val CACHE_MILLIS = 10 * 60 * 1000L
    private const val FALLBACK_MILLIS = 10 * 60 * 1000L
    private const val REFUSED_WINDOW_MILLIS = 90 * 1000L

    private val initDone = CountDownLatch(1)

    @Volatile
    private var ready = false

    // Folder where yt-dlp keeps what it downloads (YouTube's player code), so the next video
    // does not download and analyse it again. Without this the library turns caching off.
    @Volatile
    private var ytCacheDir: String? = null

    /**
     * One yt-dlp run per video lists every format. It is saved for a few minutes (and shared
     * with a run that is still in progress), so switching quality, replaying or a retry
     * does not ask YouTube again. Links are tied to your IP, so errors drop the saved list.
     */
    private class Entry(val time: Long, fetch: () -> List<VideoFormat>) {
        @Volatile
        var failed = false

        val task = FutureTask<List<VideoFormat>> {
            try {
                fetch()
            } catch (e: Throwable) {
                failed = true
                throw e
            }
        }
    }

    private val cache = HashMap<String, Entry>()

    /** Thrown when yt-dlp cannot give a link. The message is meant to be shown to the user. */
    class YtDlpException(message: String, cause: Throwable? = null) :
        RuntimeException(message, cause)

    /** One downloadable stream: its link plus the request headers yt-dlp says it needs. */
    class Source(val url: String, val headers: Map<String, String>)

    /** The video, and the separate audio when the video file has no sound of its own. */
    class Streams(val video: Source, val audio: Source?)

    @Volatile
    private var useUntil = 0L

    /**
     * Videos normally use NewPipe's own (fast) links. When YouTube refuses one (403/410),
     * this switches to yt-dlp for the next [FALLBACK_MILLIS], then NewPipe is tried again.
     */
    @JvmStatic
    fun markExtractorFailed() {
        useUntil = System.currentTimeMillis() + FALLBACK_MILLIS
    }

    private var lastRefusedUrl: String? = null
    private var lastRefusedTime = 0L

    /**
     * Called whenever YouTube refuses a link. A single refusal is usually just an old link
     * (for example after switching Wi-Fi to mobile data), and a fresh link from NewPipe's
     * extractor fixes it in about a second. If the same video is refused again right after
     * that, YouTube is really blocking us, so switch to yt-dlp.
     */
    @JvmStatic
    @Synchronized
    fun onLinkRefused(videoUrl: String) {
        val now = System.currentTimeMillis()
        if (videoUrl == lastRefusedUrl && now - lastRefusedTime < REFUSED_WINDOW_MILLIS) {
            markExtractorFailed()
        }
        lastRefusedUrl = videoUrl
        lastRefusedTime = now
    }

    /** True while yt-dlp should be used instead of NewPipe's own links. */
    @JvmStatic
    fun shouldUse(): Boolean = isSupported() && System.currentTimeMillis() < useUntil

    /** yt-dlp only works on Android 7 (API 24) and newer. */
    @JvmStatic
    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= 24

    /**
     * Called once from [org.schabi.newpipe.App.onCreate]. Initialises yt-dlp on a background
     * thread (the first start unpacks Python, which can take seconds) and then updates it
     * to the newest stable version.
     */
    @JvmStatic
    fun start(context: Context) {
        if (!isSupported()) return
        val appContext = context.applicationContext
        ytCacheDir = java.io.File(appContext.cacheDir, "yt-dlp").absolutePath
        Thread(
            {
                try {
                    YoutubeDL.getInstance().init(appContext)
                    ready = true
                } catch (e: Throwable) {
                    Log.e(TAG, "yt-dlp failed to initialise", e)
                } finally {
                    initDone.countDown()
                }
                if (ready) {
                    try {
                        YoutubeDL.getInstance()
                            .updateYoutubeDL(appContext, YoutubeDL.UpdateChannel.STABLE)
                    } catch (e: Throwable) {
                        Log.w(TAG, "yt-dlp update failed (using the bundled version)", e)
                    }
                }
            },
            "ytdlp-init"
        ).start()
    }

    /** Forget the saved links of a video, e.g. after a playback error. */
    @JvmStatic
    fun invalidate(videoUrl: String) {
        synchronized(cache) { cache.remove(videoUrl) }
    }

    /**
     * Returns the best stream(s) for [videoUrl] no taller than [maxHeight] pixels
     * (use 0 for the default of 1080). Retries once with a fresh request if the first
     * attempt fails, then throws a [YtDlpException] with a readable message.
     */
    @JvmStatic
    fun getStreams(videoUrl: String, maxHeight: Int): Streams {
        if (!initDone.await(INIT_WAIT_SECONDS, TimeUnit.SECONDS) || !ready) {
            throw YtDlpException("yt-dlp is not ready (it failed to start or is still starting)")
        }

        var lastError: Throwable? = null
        repeat(2) { attempt ->
            try {
                return pick(formatsOf(videoUrl), maxHeight)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                lastError = if (e is ExecutionException) e.cause ?: e else e
                invalidate(videoUrl)
                Log.w(TAG, "yt-dlp attempt ${attempt + 1} failed", lastError)
            }
        }
        throw YtDlpException(
            "yt-dlp could not get a playable link: ${lastError?.message ?: "unknown error"}",
            lastError
        )
    }

    private fun formatsOf(videoUrl: String): List<VideoFormat> {
        var creator = false
        val entry = synchronized(cache) {
            val old = cache[videoUrl]
            val stale = old != null && old.task.isDone &&
                (old.failed || System.currentTimeMillis() - old.time > CACHE_MILLIS)
            if (old == null || stale) {
                creator = true
                Entry(System.currentTimeMillis()) { fetchFormats(videoUrl) }
                    .also { cache[videoUrl] = it }
            } else {
                old
            }
        }
        if (creator) entry.task.run()
        return entry.task.get()
    }

    private fun fetchFormats(videoUrl: String): List<VideoFormat> {
        val started = System.currentTimeMillis()
        val request = YoutubeDLRequest(videoUrl).apply {
            addOption("--no-playlist")
            ytCacheDir?.let { addOption("--cache-dir", it) }
            // Skip extra playlist files and translated subtitles that we never use
            addOption("--extractor-args", "youtube:skip=hls,dash,translated_subs")
        }
        val info = YoutubeDL.getInstance().getInfo(request)
        Log.i(TAG, "yt-dlp took ${System.currentTimeMillis() - started} ms")

        val formats = ArrayList<VideoFormat>()
        info.formats?.let { formats.addAll(it) }
        info.requestedFormats?.let { formats.addAll(it) }
        val usable = formats.filter { isPlayable(it) }
        if (usable.isEmpty()) {
            val url = info.url ?: throw YtDlpException("yt-dlp returned no stream URL")
            throw YtDlpException("yt-dlp found no playable format (only $url)")
        }
        return usable
    }

    private fun isPlayable(f: VideoFormat): Boolean {
        val url = f.url ?: return false
        return f.ext in setOf("mp4", "webm", "m4a") &&
            !url.contains("/manifest/") && !url.contains(".m3u8")
    }

    private fun hasVideo(f: VideoFormat) = f.vcodec != null && f.vcodec != "none"
    private fun hasAudio(f: VideoFormat) = f.acodec != null && f.acodec != "none"

    private fun source(f: VideoFormat) = Source(f.url!!, f.httpHeaders ?: emptyMap())

    private fun pick(formats: List<VideoFormat>, maxHeight: Int): Streams {
        val h = if (maxHeight > 0) maxHeight else DEFAULT_MAX_HEIGHT

        val videoOnly = formats.filter { hasVideo(it) && !hasAudio(it) && it.height > 0 }
        val audioOnly = formats.filter { hasAudio(it) && !hasVideo(it) }

        if (videoOnly.isNotEmpty() && audioOnly.isNotEmpty()) {
            var candidates = videoOnly.filter { it.height <= h }
            if (candidates.isEmpty()) candidates = listOf(videoOnly.minBy { it.height })
            // AV1 cannot be played by many phones: only use it when nothing else exists
            val noAv1 = candidates.filter { it.vcodec?.startsWith("av01") != true }
            if (noAv1.isNotEmpty()) candidates = noAv1
            val video = candidates.maxWith(
                compareBy<VideoFormat>({ it.height }, { it.fps }, { it.tbr })
            )

            // Skip dubbed and "DRC" tracks when the original/default audio is listed
            var audios = audioOnly
            val defaults = audios.filter {
                it.formatNote?.contains("default", ignoreCase = true) == true
            }
            if (defaults.isNotEmpty()) audios = defaults
            val noDrc = audios.filter { it.formatNote?.contains("drc", ignoreCase = true) != true }
            if (noDrc.isNotEmpty()) audios = noDrc
            val audio = audios.maxWith(
                compareBy<VideoFormat>({ it.abr }, { if (it.ext == "m4a") 1 else 0 })
            )
            return Streams(source(video), source(audio))
        }

        // Single file with sound (usually 360p)
        val combined = formats.filter { hasVideo(it) && hasAudio(it) }
        val best = combined.filter { it.height <= h }.maxByOrNull { it.height }
            ?: combined.maxByOrNull { it.height }
            ?: throw YtDlpException("yt-dlp found no playable video format")
        return Streams(source(best), null)
    }
}
