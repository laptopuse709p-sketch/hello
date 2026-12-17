package org.schabi.newpipe.player.resolver

import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest

object YtDlpResolver {
    /** yt-dlp only works on Android 7 (API 24) and newer. */
    @JvmStatic
    fun isSupported(): Boolean = android.os.Build.VERSION.SDK_INT >= 24

    @JvmStatic
    fun getStreamUrl(videoUrl: String): String {
        val req = YoutubeDLRequest(videoUrl).apply {
            addOption("-f", "best[ext=mp4]/best")
            addOption("--no-playlist")
        }
        return YoutubeDL.getInstance().getInfo(req).url
            ?: error("yt-dlp returned no URL")
    }
}
