package jp.hiyori.app.supertonic.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Plays Supertonic's 44.1 kHz mono PCM WAV output through Android AudioTrack. */
class SupertonicAudioPlayer {
    @Volatile private var activeTrack: AudioTrack? = null

    suspend fun play(wav: ByteArray) = withContext(Dispatchers.IO) {
        require(wav.size > 44) { "音声データが空です" }
        val pcm = wav.copyOfRange(44, wav.size)
        val sampleCount = pcm.size / 2
        val minBuffer = AudioTrack.getMinBufferSize(
            44100, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        check(minBuffer > 0) { "この端末では音声を再生できません（AudioTrack: $minBuffer）" }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(44100)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuffer, 8192))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        check(track.state == AudioTrack.STATE_INITIALIZED) {
            track.release()
            "音声を再生できませんでした（AudioTrack初期化失敗）"
        }
        activeTrack = track
        try {
            track.play()
            var offset = 0
            while (offset < pcm.size) {
                val written = track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                check(written > 0) { "音声データを再生機器に渡せませんでした（$written）" }
                offset += written
            }
            while (track.playbackHeadPosition < sampleCount && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                delay(20)
            }
            check(track.playbackHeadPosition >= sampleCount) { "音声の再生が完了しませんでした" }
        } finally {
            if (activeTrack === track) activeTrack = null
            runCatching { track.stop() }
            track.release()
        }
    }

    fun stop() {
        val track = activeTrack
        if (track != null) {
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
        }
    }
}
