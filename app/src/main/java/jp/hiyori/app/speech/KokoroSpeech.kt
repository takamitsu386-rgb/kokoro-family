package jp.hiyori.app.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import com.google.mediapipe.tasks.audio.texttospeech.SynthesisOptions
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeech
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeechOptions
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * On-device Japanese female Kokoro speech engine.
 *
 * The model is downloaded to app-private storage (not packaged in the APK), then reused offline.
 */
class KokoroSpeech(private val context: Context) {
    companion object {
        const val DEFAULT_VOICE = "jf_alpha"
        val JAPANESE_FEMALE_VOICES = listOf(
            "jf_alpha",
            "jf_gongitsune",
            "jf_nezumi",
            "jf_tebukuro"
        )
        private const val MODEL_FILE_NAME = "kokoro_int8_fp16.litertlm"
        private const val MODEL_URL =
            "https://huggingface.co/litert-community/Kokoro-82M/resolve/main/kokoro_int8_fp16.litertlm"
        private const val MODEL_SHA256 =
            "e7b931ee5d4b7104012a838c9eee240d19ea69cb3ca269041a3274f83dbb7fa1"
    }

    private val modelFile: File
        get() = File(context.filesDir, MODEL_FILE_NAME)

    @Volatile
    private var engine: TextToSpeech? = null

    @Volatile
    private var activeTrack: AudioTrack? = null

    private val stopRequested = AtomicBoolean(false)

    fun hasModel(): Boolean = modelFile.isFile && modelFile.length() > 0L

    suspend fun downloadModel(onProgress: (Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        if (hasModel() && sha256(modelFile) == MODEL_SHA256) return@withContext
        modelFile.delete()
        val temporary = File(context.filesDir, "$MODEL_FILE_NAME.part")
        temporary.delete()

        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            requestMethod = "GET"
        }
        try {
            connection.connect()
            check(connection.responseCode in 200..299) {
                "音声モデルの取得に失敗しました（HTTP ${connection.responseCode}）"
            }
            val total = connection.contentLengthLong.coerceAtLeast(0L)
            var downloaded = 0L
            connection.inputStream.use { input ->
                temporary.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var lastReport = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        downloaded += count
                        if (downloaded - lastReport >= 1024 * 1024 || (total > 0 && downloaded == total)) {
                            onProgress(downloaded, total)
                            lastReport = downloaded
                        }
                    }
                }
            }
            check(temporary.isFile && temporary.length() > 0L) { "音声モデルが空でした" }
            check(sha256(temporary) == MODEL_SHA256) { "音声モデルの確認に失敗しました。もう一度お試しください" }
            check(temporary.renameTo(modelFile)) { "音声モデルを保存できませんでした" }
            onProgress(downloaded, if (total > 0L) total else downloaded)
        } finally {
            connection.disconnect()
            temporary.delete()
        }
    }

    suspend fun initialize(): List<String> = withContext(Dispatchers.IO) {
        check(hasModel()) { "先に音声モデルを準備してください" }
        engine?.close()
        engine = null

        fun options(delegate: Delegate) = TextToSpeechOptions(
            baseOptions = BaseOptions.builder()
                .setModelAssetPath(modelFile.absolutePath)
                .setDelegate(delegate)
                .build(),
            defaultVoiceId = DEFAULT_VOICE,
            speakingRate = 1.0f,
            targetBucket = 64,
            cacheDirectory = context.cacheDir.absolutePath
        )

        val loaded = try {
            TextToSpeech.create(options(Delegate.GPU))
        } catch (_: Exception) {
            TextToSpeech.create(options(Delegate.CPU))
        }
        val voices = loaded.listVoices().map { it.voiceId }
            .filter { it in JAPANESE_FEMALE_VOICES }
        check(voices.isNotEmpty()) { "日本語の女性音声が見つかりませんでした" }
        engine = loaded
        voices
    }

    suspend fun speak(text: String, voiceId: String = DEFAULT_VOICE) = withContext(Dispatchers.IO) {
        require(voiceId in JAPANESE_FEMALE_VOICES) { "選択できない音声です" }
        stopRequested.set(false)
        val activeEngine = engine ?: error("音声エンジンが準備できていません")
        val result = activeEngine.synthesize(text, SynthesisOptions(voiceId = voiceId))
        check(!stopRequested.get()) { "読み上げを停止しました" }
        check(result.samples.isNotEmpty()) { "音声を作成できませんでした" }
        play(result.samples, result.sampleRateHz)
    }

    fun stop() {
        stopRequested.set(true)
        try {
            activeTrack?.let { track ->
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.pause()
                track.flush()
                track.stop()
            }
        } catch (_: IllegalStateException) {
        }
    }

    fun close() {
        stop()
        engine?.close()
        engine = null
    }

    private fun play(samples: FloatArray, sampleRateHz: Int) {
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRateHz)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(samples.size * Float.SIZE_BYTES)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        check(track.state == AudioTrack.STATE_INITIALIZED) {
            track.release()
            "音声を再生できませんでした"
        }
        activeTrack = track
        try {
            val written = track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
            check(written == samples.size) { "音声データを再生機器に渡せませんでした" }
            track.play()
            val deadline = SystemClock.elapsedRealtime() +
                samples.size * 1000L / sampleRateHz + 2_000L
            while (!stopRequested.get() &&
                track.playbackHeadPosition < samples.size &&
                SystemClock.elapsedRealtime() < deadline
            ) {
                SystemClock.sleep(20)
            }
        } finally {
            activeTrack = null
            try {
                track.stop()
            } catch (_: IllegalStateException) {
            }
            track.release()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
