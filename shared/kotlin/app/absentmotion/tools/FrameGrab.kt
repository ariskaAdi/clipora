package app.absentmotion.tools

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import app.absentmotion.export.MediaStoreExport
import androidx.compose.ui.graphics.ImageBitmap
import app.absentmotion.library.openableUri
import app.absentmotion.platform.asImageBitmap
import app.absentmotion.platform.scaledFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentSkipListMap

enum class FrameFormat(val label: String, val mime: String, val extension: String, val compress: Bitmap.CompressFormat, val quality: Int) {
    Jpg("JPG", "image/jpeg", "jpg", Bitmap.CompressFormat.JPEG, 95),
    Png("PNG", "image/png", "png", Bitmap.CompressFormat.PNG, 100),
}

fun frameStepUs(fps: Float): Long = (1_000_000.0 / fps.takeIf { it in 1f..240f }.let { it ?: 30f }).toLong().coerceAtLeast(1)

fun frameSide(width: Int, height: Int): Int = maxOf(width, height, 1).coerceAtMost(memorySide().coerceAtLeast(720))

suspend fun saveFrames(
    context: Context, uri: Uri, timesUs: List<Long>, side: Int, format: FrameFormat, progress: (Int) -> Unit,
): Int = withContext(Dispatchers.IO) {
    val gallery = MediaStoreExport(context)
    val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.ROOT).format(Date())
    val retriever = MediaMetadataRetriever()
    var saved = 0
    try {
        retriever.setDataSource(context, Uri.parse(openableUri(uri.toString())))
        for ((i, time) in timesUs.withIndex()) {
            currentCoroutineContext().ensureActive()
            withContext(Dispatchers.Main) { progress(i + 1) }
            val frame = runCatching { retriever.scaledFrame(time, MediaMetadataRetriever.OPTION_CLOSEST, side, side) }.getOrNull() ?: continue
            try {
                gallery.save(null, "Frame $stamp-${i + 1}.${format.extension}", format.mime) { out -> frame.compress(format.compress, format.quality, out) }
                saved++
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                frame.recycle()
            }
        }
    } finally {
        retriever.release()
    }
    saved
}

class FrameScrub private constructor(private val retriever: MediaMetadataRetriever) {
    private val lock = Mutex()
    private var closed = false

    suspend fun frame(timeUs: Long, side: Int, exact: Boolean): ImageBitmap? = lock.withLock {
        if (closed) return@withLock null
        withContext(Dispatchers.IO) {
            runCatching {
                retriever.scaledFrame(timeUs, if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC, side, side)?.asImageBitmap()
            }.getOrNull()
        }
    }

    fun close() {
        CoroutineScope(Dispatchers.IO).launch {
            lock.withLock {
                closed = true
                runCatching { retriever.release() }
            }
        }
    }

    companion object {
        suspend fun open(context: Context, uri: Uri): FrameScrub? = withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, Uri.parse(openableUri(uri.toString())))
                FrameScrub(retriever)
            } catch (_: Exception) {
                runCatching { retriever.release() }
                null
            }
        }
    }
}

class StillCache {
    private val stills = ConcurrentSkipListMap<Long, ImageBitmap>()

    fun nearest(timeUs: Long): ImageBitmap? {
        val below = stills.floorEntry(timeUs)
        val above = stills.ceilingEntry(timeUs)
        return when {
            below == null -> above?.value
            above == null -> below.value
            timeUs - below.key <= above.key - timeUs -> below.value
            else -> above.value
        }
    }

    suspend fun fill(context: Context, uri: Uri, durationUs: Long, side: Int = 160, most: Int = 200) = withContext(Dispatchers.IO) {
        if (durationUs <= 0) return@withContext
        val step = maxOf(500_000L, durationUs / most)
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, Uri.parse(openableUri(uri.toString())))
            var time = 0L
            while (time < durationUs) {
                currentCoroutineContext().ensureActive()
                runCatching { retriever.scaledFrame(time, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, side, side) }.getOrNull()?.let { stills[time] = it.asImageBitmap() }
                time += step
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        } finally {
            runCatching { retriever.release() }
        }
    }
}
