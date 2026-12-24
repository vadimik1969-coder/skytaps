package io.github.himanshujain112.skytaps.live

import android.content.Context
import io.github.himanshujain112.skytaps.chat.UserNotice
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.LibVosk
import io.github.himanshujain112.skytaps.control.SpeechHints
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

internal const val SAMPLE_RATE = 16_000
private data class SpeechModel(val name: String, val sha256: String)
private val ENGLISH = SpeechModel("vosk-model-small-en-us-0.15",
    "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498")
private val RUSSIAN = SpeechModel("vosk-model-small-ru-0.22",
    "961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4")

class OfflineSpeech(context: Context) {
    private val root = context.noBackupFilesDir
    private val englishFolder = File(root, ENGLISH.name)
    private val russianFolder = File(root, RUSSIAN.name)
    internal val russianModelFolder: File get() = russianFolder
    internal val englishModelFolder: File get() = englishFolder
    private val englishInstalled = MutableStateFlow(File(englishFolder, "am/final.mdl").isFile)
    private val russianInstalled = MutableStateFlow(File(russianFolder, "am/final.mdl").isFile)
    val englishAvailable = englishInstalled.asStateFlow()
    val russianAvailable = russianInstalled.asStateFlow()
    private val lock = Mutex()

    suspend fun download(russian: Boolean, progress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        lock.withLock {
            val model = if (russian) RUSSIAN else ENGLISH
            val folder = if (russian) russianFolder else englishFolder
            val installed = if (russian) russianInstalled else englishInstalled
            if (installed.value) return@withLock
            val staging = File(root, "${model.name}-staging")
            val archive = File(root, "${model.name}.zip")
            val client = OkHttpClient.Builder().callTimeout(6, TimeUnit.MINUTES)
                .readTimeout(30, TimeUnit.SECONDS).followSslRedirects(false).build()
            val call = client.newCall(Request.Builder().url("https://alphacephei.com/vosk/models/${model.name}.zip").build())
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                call.execute().use { response ->
                    if (!response.isSuccessful) throw IOException()
                    val input = response.body?.byteStream() ?: throw IOException()
                    archive.outputStream().buffered().use { out ->
                        val data = ByteArray(64 * 1024)
                        var total = 0L
                        var reported = 0
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(data)
                            if (n == -1) break
                            total += n
                            require(total <= 100_000_000L)
                            digest.update(data, 0, n)
                            out.write(data, 0, n)
                            val expected = response.body?.contentLength()?.takeIf { it > 0 } ?: 46_000_000L
                            val percent = (total * 99 / expected).toInt().coerceIn(0, 99)
                            if (reported != percent) {
                                reported = percent
                                withContext(Dispatchers.Main) { progress(percent) }
                            }
                        }
                        require(total > 1_000_000L)
                    }
                }
                require(digest.digest().joinToString("") { "%02x".format(it) } == model.sha256)
                staging.deleteRecursively()
                staging.mkdirs()
                val root = staging.canonicalPath + File.separator
                ZipInputStream(archive.inputStream().buffered()).use { zip ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val entry = zip.nextEntry ?: break
                        require(entry.name.startsWith("${model.name}/"))
                        if (entry.isDirectory) continue
                        val file = File(staging, entry.name.removePrefix("${model.name}/"))
                        require(file.canonicalPath.startsWith(root))
                        file.parentFile?.mkdirs()
                        file.outputStream().use { zip.copyTo(it) }
                    }
                }
                require(File(staging, "am/final.mdl").isFile)
                if (folder.exists()) folder.deleteRecursively()
                check(staging.renameTo(folder))
                installed.value = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw UserNotice("Не удалось установить модель офлайн-распознавания речи. Проверьте подключение к интернету и свободное место, затем повторите попытку.")
            } finally {
                call.cancel()
                staging.deleteRecursively()
                archive.delete()
            }
        }
    }

    internal suspend fun run(pcm: Flow<ByteArray>, hints: SpeechHints, russian: Boolean,
        onReady: () -> Unit, onTranscript: (String, Boolean) -> Unit) =
        withContext(Dispatchers.Default) {
            val folder = if (russian) russianFolder else englishFolder
            val installed = if (russian) russianInstalled else englishInstalled
            if (!installed.value) throw UserNotice("Сначала загрузите модель офлайн-распознавания речи в Скайтапс.")
            // Vosk can print an entire dynamic vocabulary at its default log level.
            LibVosk.vosk_set_log_level(-2)
            Model(folder.path).use { model ->
                Recognizer(model, SAMPLE_RATE.toFloat()).use { decoder ->
                    decoder.setMaxAlternatives(6)
                    decoder.setEndpointerDelays(5f, 0.36f, 18f)
                    Recognizer(model, SAMPLE_RATE.toFloat(), hints.grammarFor(russian)).use { command ->
                        // Both decoders see the same samples. Only the open decoder sets the boundary.
                        command.setWords(true)
                        command.setEndpointerDelays(30f, 25f, 30f)
                        withContext(Dispatchers.Main) { onReady() }
                        var partial = ""
                        pcm.collect { block ->
                            currentCoroutineContext().ensureActive()
                            command.acceptWaveForm(block, block.size)
                            val final = decoder.acceptWaveForm(block, block.size)
                            val text = if (final) {
                                val result = JSONObject(decoder.result)
                                val free = result.optJSONArray("alternatives")?.let { choices ->
                                    List(choices.length()) { choices.getJSONObject(it).optString("text") }
                                        .filter(String::isNotBlank)
                                }.orEmpty().ifEmpty { listOf(result.optString("text")) }
                                val candidate = JSONObject(command.finalResult)
                                val words = candidate.optJSONArray("result")
                                val score = if (words == null || words.length() == 0) 0.0
                                    else (0 until words.length()).map { words.getJSONObject(it).optDouble("conf", 0.0) }.average()
                                hints.choose(free, candidate.optString("text"), score)
                            } else JSONObject(decoder.partialResult).optString("partial")
                            if (final || text != partial) {
                                partial = if (final) "" else text
                                withContext(Dispatchers.Main) { onTranscript(text, final) }
                            }
                        }
                    }
                }
            }
        }
}
