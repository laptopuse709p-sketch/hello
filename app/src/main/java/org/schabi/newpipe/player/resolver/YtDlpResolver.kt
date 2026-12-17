package org.schabi.newpipe.player.resolver

import android.content.Context
import android.os.Build
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Gets a playable YouTube stream link from yt-dlp.
 * Must only be called off the main thread (it waits for yt-dlp and runs it).
 */
object YtDlpResolver {
    private const val TAG = "YtDlpResolver"
    private const val INIT_WAIT_SECONDS = 90L

    private val initDone = CountDownLatch(1)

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

    /**
     * Returns a playable stream URL for [videoUrl]. Retries once with a fresh request if the
     * first attempt fails, then throws a [YtDlpException] with a readable message.
     */
    @JvmStatic
    fun getStreamUrl(videoUrl: String): String {
        if (!initDone.await(INIT_WAIT_SECONDS, TimeUnit.SECONDS) || !ready) {
            throw YtDlpException("yt-dlp is not ready (it failed to start or is still starting)")
        }

        var lastError: Throwable? = null
        repeat(2) { attempt ->
            try {
                return fetchUrl(videoUrl)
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

    private fun fetchUrl(videoUrl: String): String {
        val request = YoutubeDLRequest(videoUrl).apply {
            addOption("-f", "best[ext=mp4]/best")
            addOption("--no-playlist")
        }
        return YoutubeDL.getInstance().getInfo(request).url
            ?: throw YtDlpException("yt-dlp returned no stream URL")
    }
}
