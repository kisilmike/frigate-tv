package local.frigatetv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.*
import org.json.JSONArray
import java.io.File

/** До трёх часовых превью; соседний файл грузится независимо от декодирования. */
class ScrubPreview(context: Context, private val cam: Camera) {
    private val cacheDir = context.cacheDir
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class Clip(val file: File, val decoder: MediaMetadataRetriever,
        val start: Double, val end: Double)
    // Карта изменяется только последовательным frame-worker, загрузки возвращают готовый Clip.
    private val clips = linkedMapOf<Long, Deferred<Clip?>>()
    private var lastFallback = 0L
    private var cachedFrames = emptyList<Pair<Double, String>>()
    private var frameListAt = 0L
    private var lastRecentName: String? = null
    private var lastRecentBitmap: Bitmap? = null

    private suspend fun recentFrame(t: Double): Bitmap? {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - frameListAt > 15000) {
            frameListAt = now
            val hour = t.toLong() / 3600 * 3600
            cachedFrames = Api.call(cam.server, "/api/preview/${cam.name}/start/$hour/end/${hour + 3600}/frames") { conn ->
                val list = JSONArray(conn.inputStream.bufferedReader().use { it.readText() })
                (0 until list.length()).mapNotNull { i ->
                    val name = list.getString(i)
                    val stamp = name.substringAfterLast('-').removeSuffix(".webp").toDoubleOrNull()
                    if (stamp != null && !name.contains('/') && !name.contains("..")) stamp to name else null
                }
            }
        }
        val nearest = cachedFrames.minByOrNull { kotlin.math.abs(it.first - t) } ?: return null
        if (kotlin.math.abs(nearest.first - t) > 30) return null
        if (lastRecentName == nearest.second) return lastRecentBitmap
        val bitmap = Api.call(cam.server, "/api/preview/${nearest.second}/thumbnail.webp") { conn ->
            conn.inputStream.use { BitmapFactory.decodeStream(it) }
        }
        lastRecentName = nearest.second
        lastRecentBitmap = bitmap
        return bitmap
    }


    private fun load(t: Double): Deferred<Clip?> {
        val bucket = t.toLong() / 3600
        return clips.getOrPut(bucket) {
            scope.async {
                var file: File? = null
                var decoder: MediaMetadataRetriever? = null
                try {
                    val list = Api.call(cam.server,
                        "/api/preview/${cam.name}/start/${t.toLong() - 1}/end/${t.toLong() + 1}") {
                        JSONArray(it.inputStream.bufferedReader().use { reader -> reader.readText() })
                    }
                    val clip = (0 until list.length()).map { list.getJSONObject(it) }
                        .firstOrNull { t >= it.getDouble("start") && t < it.getDouble("end") }
                        ?: return@async null
                    val src = clip.getString("src")
                    require(src.startsWith("/clips/previews/") && !src.contains(".."))
                    val local = File.createTempFile("scrub-", ".mp4", cacheDir)
                    file = local
                    Api.call(cam.server, src, 12000) { conn ->
                        conn.inputStream.use { input -> local.outputStream().use { out ->
                            val buffer = ByteArray(32768)
                            var total = 0
                            while (true) {
                                ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                total += n
                                require(total <= 32 * 1024 * 1024) { "Preview too large" }
                                out.write(buffer, 0, n)
                            }
                        } }
                    }
                    val retriever = MediaMetadataRetriever()
                    decoder = retriever
                    retriever.setDataSource(local.absolutePath)
                    Clip(local, retriever, clip.getDouble("start"), clip.getDouble("end"))
                } catch (e: Exception) {
                    decoder?.release()
                    file?.delete()
                    if (e is CancellationException) throw e
                    null
                }
            }
        }
    }

    private suspend fun trim(current: Long, neighbor: Long?) {
        // Текущий, соседний по ходу движения и один предыдущий: не более трёх файлов.
        val keep = setOfNotNull(current, neighbor)
        while (clips.size > 3) {
            val key = clips.keys.firstOrNull { it !in keep && clips[it]?.isCompleted == true } ?: break
            val job = clips.remove(key) ?: continue
            // Незавершённую загрузку не отменяем до получения результата: иначе потеряем файл.
            dispose(job.await())
        }
    }

    private fun dispose(clip: Clip?) {
        clip?.decoder?.release()
        clip?.file?.delete()
    }

    suspend fun frame(t: Double, direction: Int = 0): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val bucket = t.toLong() / 3600
            trim(bucket, null)
            if (bucket == Api.nowSec(cam.server).toLong() / 3600) {
                // Текущий час ещё не собран в MP4; предыдущий можно готовить заранее.
                if (direction < 0) load((bucket - 1) * 3600.0 + 1800)
                recentFrame(t)?.let { return@withContext it }
            }
            val clip = load(t).await()
            if (clip != null && t >= clip.start && t < clip.end) {
                val neighbor = if (direction == 0) null else bucket + direction
                trim(bucket, neighbor)
                if (neighbor != null && neighbor < Api.nowSec(cam.server).toLong() / 3600) {
                    // Загрузка и подготовка декодера идут параллельно с показом текущего часа.
                    load(neighbor * 3600.0 + 1800)
                    trim(bucket, neighbor)
                }
                clip.decoder.getScaledFrameAtTime(((t - clip.start) * 1_000_000).toLong(),
                    MediaMetadataRetriever.OPTION_CLOSEST, 640, 360)?.let { return@withContext it }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* старый Frigate или нет превью */ }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastFallback < 1000) return@withContext null
        lastFallback = now
        Api.recordingFrame(cam, t.toLong())
    }

    suspend fun release() {
        // Дождаться загрузок, чтобы освободить каждый созданный декодер и удалить файлы.
        try {
            clips.values.forEach { job ->
                try { dispose(job.await()) } catch (_: CancellationException) { }
            }
        } finally { scope.cancel(); clips.clear() }
    }
}
