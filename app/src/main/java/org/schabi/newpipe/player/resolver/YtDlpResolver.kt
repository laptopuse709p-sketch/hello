package org.schabi.newpipe.player.resolver

import android.content.Context
import android.os.Build
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Gets a playable YouTube stream link from yt-dlp.
 * Must only be called off the main thread (it waits for yt-dlp and runs it).
 */
object YtDlpResolver {
    private const val TAG = "YtDlpResolver"
    private const val INIT_WAIT_SECONDS = 90L
    private const val DEFAULT_MAX_HEIGHT = 1080

    private const val CACHE_MILLIS = 10 * 60 * 1000L

    private val initDone = CountDownLatch(1)

    private class Cached(val streams: Streams, val time: Long)

    // Asking yt-dlp takes seconds, so reuse a link for a short time (replay, quality
    // switch, rotating the screen). Links are tied to your IP, so errors drop the cache.
    private val cache = ConcurrentHashMap<String, Cached>()

    @Volatile
    private var ready = false

    /** Thrown when yt-dlp cannot give a link. The message is meant to be shown to the user. */
    class YtDlpException(message: String, cause: Throwable? = null) :
        RuntimeException(message, cause)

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
        Thread(
            {
                try {
                    YoutubeDL.getInstance().init(appContext)
                    FFmpeg.getInstance().init(appContext)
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

    /** One downloadable stream: its link plus the request headers yt-dlp says it needs. */
    class Source(val url: String, val headers: Map<String, String>)

    /** The video, and the separate audio when the video file has no sound of its own. */
    class Streams(val video: Source, val audio: Source?)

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

        val key = "$videoUrl|$maxHeight"
        val cached = cache[key]
        if (cached != null && System.currentTimeMillis() - cached.time < CACHE_MILLIS) {
            return cached.streams
        }

        var lastError: Throwable? = null
        repeat(2) { attempt ->
            try {
                val started = System.currentTimeMillis()
                val streams = fetchStreams(videoUrl, maxHeight)
                Log.i(TAG, "yt-dlp took ${System.currentTimeMillis() - started} ms")
                cache[key] = Cached(streams, System.currentTimeMillis())
                return streams
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "yt-dlp attempt ${attempt + 1} failed", e)
            }
        }
        throw YtDlpException(
            "yt-dlp could not get a playable link: ${lastError?.message ?: "unknown error"}",
            lastError
        )
    }

    /** Forget the saved links of a video, e.g. after a playback error, so the next try is fresh. */
    @JvmStatic
    fun invalidate(videoUrl: String) {
        cache.keys.removeAll { it.startsWith("$videoUrl|") }
    }

    private fun fetchStreams(videoUrl: String, maxHeight: Int): Streams {
        val h = if (maxHeight > 0) maxHeight else DEFAULT_MAX_HEIGHT
        // 1) separate video (not AV1, which many phones cannot decode) + audio,
        // 2) the same allowing AV1, 3) a single file with sound as a last resort
        val format = "bv*[height<=$h][vcodec!^=av01]+ba/bv*[height<=$h]+ba/b[height<=$h]/b"
        val request = YoutubeDLRequest(videoUrl).apply {
            addOption("-f", format)
            addOption("--no-playlist")
        }
        val info = YoutubeDL.getInstance().getInfo(request)

        val formats = info.requestedFormats
        if (formats != null && formats.size >= 2) {
            val video = formats.firstOrNull { hasVideo(it.vcodec) && it.url != null }
            val audio = formats.firstOrNull { !hasVideo(it.vcodec) && it.url != null }
            if (video != null && audio != null) {
                return Streams(
                    Source(video.url!!, video.httpHeaders ?: emptyMap()),
                    Source(audio.url!!, audio.httpHeaders ?: emptyMap())
                )
            }
        }

        val url = info.url ?: formats?.firstOrNull { it.url != null }?.url
            ?: throw YtDlpException("yt-dlp returned no stream URL")
        return Streams(Source(url, info.httpHeaders ?: emptyMap()), null)
    }

    private fun hasVideo(codec: String?) = codec != null && codec != "none"
}
