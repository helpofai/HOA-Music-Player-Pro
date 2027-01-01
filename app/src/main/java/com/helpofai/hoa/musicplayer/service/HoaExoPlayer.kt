package com.helpofai.hoa.musicplayer.service

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.helpofai.hoa.musicplayer.R
import com.helpofai.hoa.musicplayer.service.playback.BassBoostProcessor
import com.helpofai.hoa.musicplayer.service.playback.BinauralProcessor
import com.helpofai.hoa.musicplayer.service.playback.InstrumentExciterProcessor
import com.helpofai.hoa.musicplayer.service.playback.MultibandCompressorProcessor
import com.helpofai.hoa.musicplayer.service.playback.NoiseCancellationProcessor
import com.helpofai.hoa.musicplayer.service.playback.ReverbProcessor
import com.helpofai.hoa.musicplayer.service.playback.StereoProcessor
import com.helpofai.hoa.musicplayer.util.PreferenceUtil
import com.helpofai.hoa.musicplayer.extensions.showToast
import com.helpofai.hoa.musicplayer.extensions.uri
import com.helpofai.hoa.musicplayer.model.Song
import com.helpofai.hoa.musicplayer.service.playback.Playback.PlaybackCallbacks
import com.helpofai.hoa.musicplayer.util.PreferenceUtil.playbackPitch
import com.helpofai.hoa.musicplayer.util.PreferenceUtil.playbackSpeed
import com.helpofai.hoa.musicplayer.util.logE

@OptIn(UnstableApi::class)
class HoaExoPlayer(context: Context) : AudioManagerPlayback(context), Player.Listener {
    private val noiseCancellationProcessor = NoiseCancellationProcessor()
    private val stereoProcessor = StereoProcessor()
    private val reverbProcessor = ReverbProcessor()
    private val bassBoostProcessor = BassBoostProcessor()
    private val instrumentExciter = InstrumentExciterProcessor()
    private val binauralProcessor = BinauralProcessor()
    private val compressor = MultibandCompressorProcessor()

    private var player: ExoPlayer = createPlayer()
    private var prepareListener: Player.Listener? = null
    override var callbacks: PlaybackCallbacks? = null

    override var isInitialized = false
        private set

    init {
        noiseCancellationProcessor.enabled = PreferenceUtil.noiseCancellationEnabled
        noiseCancellationProcessor.strength = PreferenceUtil.noiseCancellationStrength
        stereoProcessor.balance = PreferenceUtil.balance
        stereoProcessor.stereoWidth = PreferenceUtil.stereoWidth
        stereoProcessor.clarity = PreferenceUtil.clarity
        instrumentExciter.clarity = PreferenceUtil.clarity
        instrumentExciter.strength = PreferenceUtil.clarity
        reverbProcessor.amount = PreferenceUtil.reverbAmount
        bassBoostProcessor.strength = PreferenceUtil.bassStrength
        binauralProcessor.spatialStrength = PreferenceUtil.spatialStrength
        compressor.enabled = PreferenceUtil.compressorEnabled
    }

    private fun createPlayer(): ExoPlayer {
        return ExoPlayer.Builder(context, createRenderersFactory())
            .build()
            .apply {
                setWakeMode(C.WAKE_MODE_LOCAL)
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    false
                )
                playbackParameters = PlaybackParameters(
                    playbackSpeed.coerceIn(0.1f, 4f),
                    playbackPitch.coerceIn(0.1f, 4f)
                )
                addListener(this@HoaExoPlayer)
            }
    }

    private fun clearPrepareListener() {
        prepareListener?.let {
            player.removeListener(it)
            prepareListener = null
        }
    }

    private fun createRenderersFactory(): DefaultRenderersFactory {
        return object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink? {
                val useFloat = enableFloatOutput || PreferenceUtil.isHighResAudio
                return DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf(
                        noiseCancellationProcessor,
                        bassBoostProcessor,
                        stereoProcessor,
                        reverbProcessor,
                        instrumentExciter,
                        binauralProcessor,
                        compressor
                    ))
                    .setEnableFloatOutput(useFloat)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
            }
        }
    }

    /**
     * @param song The song object you want to play
     * @return True if the `player` has been prepared and is ready to play, false otherwise
     */
    override fun setDataSource(
        song: Song,
        force: Boolean,
        completion: (success: Boolean) -> Unit,
    ) {
        isInitialized = false
        val mediaItem = MediaItem.fromUri(song.uri)
        try {
            handler.post {
                clearPrepareListener()
                player.setMediaItem(mediaItem)
                player.playbackParameters = PlaybackParameters(
                    playbackSpeed.coerceIn(0.1f, 4f),
                    playbackPitch.coerceIn(0.1f, 4f)
                )

                val listener = object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY) {
                            clearPrepareListener()
                            isInitialized = true
                            completion(true)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        clearPrepareListener()
                        completion(false)
                    }
                }
                prepareListener = listener
                player.addListener(listener)
                player.prepare()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            completion(false)
        }
    }

    /**
     * Set the MediaPlayer to start when this MediaPlayer finishes playback.
     *
     * @param path The path of the file, or the http/rtsp URL of the stream you want to play
     */
    override fun setNextDataSource(path: Uri?) {}

    /**
     * Starts or resumes playback.
     */
    override fun start(): Boolean {
        super.start()
        return try {
            player.play()
            true
        } catch (e: IllegalStateException) {
            e.printStackTrace()
            false
        }
    }

    /**
     * Resets the MediaPlayer to its uninitialized state.
     */
    override fun stop() {
        super.stop()
        clearPrepareListener()
        player.stop()
        isInitialized = false
    }

    /**
     * Releases resources associated with this MediaPlayer object.
     */
    override fun release() {
        stop()
        player.removeListener(this)
        player.release()
    }

    /**
     * Pauses playback. Call start() to resume.
     */
    override fun pause(): Boolean {
        super.pause()
        return try {
            player.pause()
            true
        } catch (e: IllegalStateException) {
            false
        }
    }

    /**
     * Checks whether the MultiPlayer is playing.
     */
    override val isPlaying: Boolean
        get() = isInitialized && player.isPlaying

    /**
     * Gets the duration of the file.
     *
     * @return The duration in milliseconds
     */
    override fun duration(): Int {
        return if (!this.isInitialized) {
            -1
        } else try {
            player.duration.toInt()
        } catch (e: Exception) {
            -1
        }
    }

    /**
     * Gets the current playback position.
     *
     * @return The current position in milliseconds
     */
    override fun position(): Int {
        return if (!this.isInitialized) {
            -1
        } else try {
            player.currentPosition.toInt()
        } catch (e: Exception) {
            -1
        }
    }

    /**
     * Gets the current playback position.
     *
     * @param whereto The offset in milliseconds from the start to seek to
     * @return The offset in milliseconds from the start to seek to
     */
    override fun seek(whereto: Int, force: Boolean): Int {
        return try {
            player.seekTo(whereto.toLong())
            whereto
        } catch (e: Exception) {
            -1
        }
    }

    override fun setVolume(vol: Float): Boolean {
        return try {
            player.volume = vol
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Sets the audio session ID.
     *
     * @param sessionId The audio session ID
     */
    @OptIn(UnstableApi::class)
    override fun setAudioSessionId(sessionId: Int): Boolean {
        return try {
            player.audioSessionId = sessionId
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Returns the audio session ID.
     *
     * @return The current audio session ID.
     */
    override val audioSessionId: Int
        @OptIn(UnstableApi::class)
        get() = player.audioSessionId

    override fun onPlaybackStateChanged(state: Int) {
        if (state == Player.STATE_ENDED) {
            callbacks?.onTrackEnded()
        } else {
            callbacks?.onPlayStateChanged()
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        logE(error)
        isInitialized = false
        clearPrepareListener()
        player.removeListener(this)
        player.release()
        player = createPlayer()
        context.showToast(R.string.unplayable_file)
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
            callbacks?.onTrackWentToNext()
            return
        }
    }

    override fun setCrossFadeDuration(duration: Int) {}

    override fun setPlaybackSpeedPitch(speed: Float, pitch: Float) {
        player.playbackParameters = PlaybackParameters(
            speed.coerceIn(0.1f, 4f),
            pitch.coerceIn(0.1f, 4f)
        )
    }

    private val handler = Handler(Looper.getMainLooper())

    override fun setBalance(balance: Float) {
        handler.post { stereoProcessor.balance = balance }
    }

    override fun setStereoWidth(width: Float) {
        handler.post { stereoProcessor.stereoWidth = width }
    }

    override fun setClarity(clarity: Float) {
        handler.post {
            stereoProcessor.clarity = clarity
            instrumentExciter.clarity = clarity
            instrumentExciter.strength = clarity
        }
    }

    override fun setBassStrength(strength: Float) {
        handler.post { bassBoostProcessor.strength = strength }
    }

    override fun setReverbAmount(amount: Float) {
        handler.post { reverbProcessor.amount = amount }
    }

    override fun setCompressorEnabled(enabled: Boolean) {
        handler.post { compressor.enabled = enabled }
    }

    override fun setSpatialStrength(strength: Float) {
        handler.post { binauralProcessor.spatialStrength = strength }
    }

    override fun setNoiseCancellationEnabled(enabled: Boolean) {
        handler.post { noiseCancellationProcessor.enabled = enabled }
    }

    override fun setNoiseCancellationStrength(strength: Float) {
        handler.post { noiseCancellationProcessor.strength = strength }
    }

    companion object {
        val TAG: String = HoaExoPlayer::class.java.simpleName
    }
}