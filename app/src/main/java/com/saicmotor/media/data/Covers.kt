package com.saicmotor.media.data

import android.content.Context
import coil.disk.DiskCache
import coil.request.ErrorResult
import coil.request.ImageResult
import com.saicmotor.media.subsonic.SubsonicClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Asks for a cover with the server and login from Settings as they are now.
 * The covers of songs in the queue carry the login as it was when the queue
 * was made, so after the password was changed they were refused (songs have
 * the same: see MediaCache.withCurrentLogin).
 */
class CoverLogin(context: Context) : Interceptor {
    private val app = context.applicationContext

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val id   = request.url.queryParameter("id")
        val size = request.url.queryParameter("size")?.toIntOrNull()
        if (!request.url.encodedPath.endsWith("/rest/getCoverArt") || id == null || size == null) return chain.proceed(request)
        val cfg = SubsonicSettings.load(app).takeIf { it.isValid } ?: return chain.proceed(request)
        return chain.proceed(request.newBuilder().url(SubsonicClient.coverArtUrl(cfg, id, size)).build())
    }
}

/**
 * Navidrome's errors come as "200 OK" with a message in place of the cover
 * (one it couldn't draw within its 10 s, or a refused login), and the image
 * loader keeps what came as the cover: it stayed blank for good.  A cover
 * that can't be read is taken off the disk, so it's fetched the next time
 * it's wanted; that goes for those kept by 1.0.25 and before, too.
 */
class DropUnreadableCovers(private val disk: () -> DiskCache) : coil.intercept.Interceptor {
    override suspend fun intercept(chain: coil.intercept.Interceptor.Chain): ImageResult {
        val result = chain.proceed(chain.request)
        if (result is ErrorResult) {
            withContext(Dispatchers.IO) { disk().remove(chain.request.diskCacheKey ?: chain.request.data.toString()) }
        }
        return result
    }
}
