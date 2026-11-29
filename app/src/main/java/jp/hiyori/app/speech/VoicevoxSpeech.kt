package jp.hiyori.app.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import jp.hiroshiba.voicevoxcore.blocking.Onnxruntime
import jp.hiroshiba.voicevoxcore.blocking.OpenJtalk
import jp.hiroshiba.voicevoxcore.blocking.Synthesizer
import jp.hiroshiba.voicevoxcore.blocking.VoiceModelFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

/**
 * VOICEVOX CORE wrapper for the bundled 春日部つむぎ voice model.
 * Voice model style ID 8 is included in voicevox_vvm 0.vvm.
 */
class VoicevoxSpeech(context: Context) {
    private val appContext = context.applicationContext
    @Volatile private var synthesizer: Synthesizer? = null
    @Volatile private var activeTrack: AudioTrack? = null

    suspend fun initialize() = withContext(Dispatchers.IO) {
        if (synthesizer != null) return@withContext
        prepareAssets()
        val runtime = Onnxruntime.loadOnce().perform()
        val openJtalk = OpenJtalk(File(appContext.filesDir, DICTIONARY_DIR).absolutePath)
        val engine = Synthesizer.builder(runtime, openJtalk).build()
        VoiceModelFile(File(appContext.filesDir, MODEL_FILE).absolutePath).use {
            engine.loadVoiceModel(it).perform()
        }
        synthesizer = engine
    }

    suspend fun speak(text: String) = withContext(Dispatchers.IO) {
        require(text.isNotBlank()) { "読み上げる文章がありません" }
        val engine = checkNotNull(synthesizer) { "VOICEVOXの準備ができていません" }
        // 「ひより」単独のときだけ、最後の「り」にアクセント核を置く。
        // ユーザー指定の語尾下降を反映し、ほかの文章の解析結果は変更しない。
        val query = if (text.trim() == "ひより") {
            engine.createAudioQueryFromKana("ヒヨ'リ", TSUMUGI_STYLE_ID)
        } else {
            engine.createAudioQuery(text, TSUMUGI_STYLE_ID)
        }
        query.outputSamplingRate = SAMPLE_RATE
        query.outputStereo = false
        // A restrained pitch lift keeps the youthful tone without making it overly high.
        // A slightly narrower intonation range gives the character a calmer delivery.
        query.pitchScale = 0.02
        query.intonationScale = 0.95
        val wav = engine.synthesis(query, TSUMUGI_STYLE_ID).perform()
        playWav(wav)
    }

    private fun prepareAssets() {
        val model = File(appContext.filesDir, MODEL_FILE)
        val dictionary = File(appContext.filesDir, DICTIONARY_DIR)
        val stamp = File(appContext.filesDir, "voicevox_tsumugi_assets_v1")
        if (stamp.exists() && model.exists() && File(dictionary, "sys.dic").exists()) return

        model.parentFile?.mkdirs()
        appContext.resources.openRawResource(
            appContext.resources.getIdentifier("voicevox_tsumugi", "raw", appContext.packageName)
        ).use { input -> FileOutputStream(model).use { input.copyTo(it) } }

        dictionary.deleteRecursively()
        dictionary.mkdirs()
        val dictionaryZipId = appContext.resources.getIdentifier(
            "voicevox_open_jtalk", "raw", appContext.packageName
        )
        ZipInputStream(appContext.resources.openRawResource(dictionaryZipId)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val output = File(appContext.filesDir, entry.name).canonicalFile
                require(output.path.startsWith(appContext.filesDir.canonicalPath + File.separator) ||
                    output == appContext.filesDir.canonicalFile) { "辞書ファイルのパスが不正です" }
                if (entry.isDirectory) {
                    output.mkdirs()
                } else {
                    output.parentFile?.mkdirs()
                    FileOutputStream(output).use { zip.copyTo(it) }
                }
                zip.closeEntry()
            }
        }
        check(File(dictionary, "sys.dic").exists()) { "OpenJTalk辞書を展開できませんでした" }
        stamp.writeText("1")
    }

    private suspend fun playWav(wav: ByteArray) {
        val parsed = parseWav(wav)
        val minBuffer = AudioTrack.getMinBufferSize(
            parsed.sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        check(minBuffer > 0) { "この端末ではVOICEVOX音声を再生できません（AudioTrack: $minBuffer）" }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(parsed.sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuffer, 8192))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        check(track.state == AudioTrack.STATE_INITIALIZED) {
            track.release()
            "VOICEVOX音声を再生できませんでした"
        }
        activeTrack = track
        try {
            track.play()
            var offset = 0
            while (offset < parsed.pcm.size) {
                val written = track.write(
                    parsed.pcm, offset, parsed.pcm.size - offset, AudioTrack.WRITE_BLOCKING
                )
                check(written > 0) { "VOICEVOX音声の再生に失敗しました（$written）" }
                offset += written
            }
            val samples = parsed.pcm.size / 2
            while (track.playbackHeadPosition < samples &&
                track.playState == AudioTrack.PLAYSTATE_PLAYING
            ) delay(20)
            check(track.playbackHeadPosition >= samples) { "VOICEVOX音声の再生が完了しませんでした" }
        } finally {
            if (activeTrack === track) activeTrack = null
            runCatching { track.stop() }
            track.release()
        }
    }

    fun stop() {
        activeTrack?.let { track ->
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
        }
    }

    private data class WavData(val sampleRate: Int, val pcm: ByteArray)

    private fun parseWav(wav: ByteArray): WavData {
        require(wav.size >= 44) { "VOICEVOXの音声データが短すぎます" }
        val buffer = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        require(String(wav, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(wav, 8, 4, Charsets.US_ASCII) == "WAVE") { "WAV形式が正しくありません" }
        var sampleRate = SAMPLE_RATE
        var channels = 1
        var bitsPerSample = 16
        var pcm: ByteArray? = null
        buffer.position(12)
        while (buffer.remaining() >= 8) {
            val id = String(wav, buffer.position(), 4, Charsets.US_ASCII)
            buffer.position(buffer.position() + 4)
            val size = buffer.int.coerceAtLeast(0)
            if (size > buffer.remaining()) break
            val payloadStart = buffer.position()
            when (id) {
                "fmt " -> if (size >= 16) {
                    val format = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                    format.position(payloadStart)
                    format.short // audio format
                    channels = format.short.toInt()
                    sampleRate = format.int
                    format.int // byte rate
                    format.short // block align
                    bitsPerSample = format.short.toInt()
                }
                "data" -> {
                    pcm = wav.copyOfRange(payloadStart, payloadStart + size)
                    break
                }
            }
            buffer.position(payloadStart + size + (size and 1))
        }
        require(channels == 1 && bitsPerSample == 16) { "VOICEVOXの音声形式に対応していません" }
        return WavData(sampleRate, requireNotNull(pcm) { "WAVの音声データが見つかりません" })
    }

    companion object {
        private const val TSUMUGI_STYLE_ID = 8
        private const val SAMPLE_RATE = 24000
        private const val MODEL_FILE = "voicevox_tsumugi.vvm"
        private const val DICTIONARY_DIR = "open_jtalk_dict"
    }
}
