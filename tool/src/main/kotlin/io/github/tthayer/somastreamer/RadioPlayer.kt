package io.github.tthayer.somastreamer

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.audio.LightAudioError
import com.thelightphone.sdk.audio.LightAudioErrorKind
import com.thelightphone.sdk.audio.LightAudioItem
import com.thelightphone.sdk.audio.LightAudioPlayback
import com.thelightphone.sdk.audio.LightAudioPlayer
import com.thelightphone.sdk.audio.LightAudioPlayerAvailability
import com.thelightphone.sdk.audio.LightAudioSource
import com.thelightphone.sdk.audio.LightMediaMetadata
import com.thelightphone.sdk.audio.LightPlayerSpec
import com.thelightphone.sdk.audio.LightStreamDisplay
import com.thelightphone.sdk.audio.NO_MEDIA_ITEM
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the screens render: the tuned station and where playback stands. */
data class RadioState(
    val station: TunedStation? = null,
    val status: RadioStatus = RadioStatus.Idle,
    val song: Song? = null,
) {
    val isPlaying: Boolean get() = status == RadioStatus.Playing

    internal fun usesPlaybackMetadata(channelId: String): Boolean =
        station?.id == channelId && (status == RadioStatus.Connecting || isPlaying)
}

sealed interface RadioStatus {
    data object Idle : RadioStatus
    /** Resolving the playlist or buffering the stream. */
    data object Connecting : RadioStatus
    data object Playing : RadioStatus
    /** Stopped, but the station is still selected so it can be played again. */
    data object Stopped : RadioStatus
    data class Failed(val message: String) : RadioStatus
}

/**
 * Process-level radio engine over a detached [LightAudioPlayer], so the stream
 * keeps playing after the tool closes. Screens observe [state] and call the
 * controls directly.
 *
 * A station is one live stream: the tool resolves the channel's `.pls` into its
 * mirror URLs and queues exactly one of them. If that mirror fails with a source
 * (network) error, the next mirror is tried before surfacing the failure.
 *
 * Not thread-safe by design: every entry point runs on the Compose main thread,
 * as does the state mirror.
 */
object RadioPlayer {

    private const val TAG = "RadioPlayer"
    private const val ARTIST = "SomaFM"

    /** What the user asked for, independent of what the player reports. */
    private data class Intent(
        val station: TunedStation? = null,
        val wantsPlay: Boolean = false,
        val failure: String? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val intent = MutableStateFlow(Intent())
    private val _state = MutableStateFlow(RadioState())
    val state: StateFlow<RadioState> = _state.asStateFlow()

    private var player: LightAudioPlayer? = null
    private var dataStore: DataStore<Preferences>? = null
    private var mirror: Job? = null
    private var tuneJob: Job? = null

    /** Mirror URLs for the tuned station, and which one is queued. */
    private var streams: List<String> = emptyList()
    private var streamIndex = 0

    /**
     * Connects to the detached playback service. Idempotent: screens can call it
     * from `willShow` without disturbing a stream in progress. A surviving
     * session is relabelled from the last tuned station, and a tune interrupted
     * by [detach] is started again.
     */
    fun attach(audio: LightAudio, store: DataStore<Preferences>) {
        if (player != null) return
        dataStore = store
        val engine = try {
            audio.newPlayer(
                LightPlayerSpec(
                    playback = LightAudioPlayback.Detached,
                    streamDisplay = LightStreamDisplay.IcyTitle,
                ),
            )
        } catch (error: Exception) {
            Log.e(TAG, "could not create the detached player", error)
            _state.value = RadioState(status = RadioStatus.Failed("Audio is unavailable."))
            return
        }
        player = engine

        mirror = scope.launch {
            if (!engine.awaitReady()) {
                // The connection was refused (or this player was released first).
                // A refusal is terminal, so surface it instead of sitting idle.
                if (engine.availability.value == LightAudioPlayerAvailability.Refused) {
                    _state.value = RadioState(status = RadioStatus.Failed("Audio is unavailable."))
                }
                return@launch
            }
            if (intent.value.station == null) {
                val tuned = withContext(Dispatchers.IO) { loadTuned(store) }
                if (tuned != null) {
                    intent.value = Intent(station = tuned, wantsPlay = engine.isPlaying.value)
                }
            }
            // A tune interrupted by [detach] queued nothing. Pick it back up, and
            // recover a stream the service dropped while the tool was away.
            val want = intent.value
            if (want.station != null && want.wantsPlay && want.failure == null &&
                engine.currentMediaItemIndex.value == NO_MEDIA_ITEM
            ) {
                tuneJob = scope.launch { reconnect(engine, want.station) }
            }
            launch { engine.error.collect { it?.let(::onPlaybackError) } }
            val currentSong = MutableStateFlow<Song?>(null)
            launch {
                engine.streamMetadata.collect { metadata ->
                    // A URL-only update doesn't change the title; item resets do.
                    if (metadata == null || metadata.title != null) {
                        currentSong.value = parseIcyTitle(metadata?.title)
                    }
                }
            }
            combine(intent, engine.isPlaying, engine.error, engine.queue, currentSong) { want, isPlaying, error, queue, song ->
                RadioState(
                    station = want.station,
                    status = statusOf(want, isPlaying, error),
                    song = song.takeIf { want.wantsPlay && isPlaying && queue.singleOrNull()?.id == want.station?.id },
                )
            }.collect { _state.value = it }
        }
    }

    /**
     * Tunes to [channel] at [quality] and starts playing. Selecting the station
     * that is already playing (or tuning in) leaves it alone; selecting it after
     * a stop or failure starts it again.
     */
    fun play(channel: Channel, quality: StreamQuality) {
        val engine = player ?: return
        val current = intent.value
        if (current.station?.id == channel.id && current.failure == null &&
            (engine.isPlaying.value || current.wantsPlay)
        ) {
            return
        }
        val station = TunedStation(id = channel.id, title = channel.title)
        tuneJob?.cancel()
        if (current.station?.id != channel.id) {
            // Switching stations: silence the old stream now rather than when the
            // new playlist finally resolves, so the new station never appears to
            // be playing over the old one's audio.
            engine.stop()
            engine.setMediaQueue(emptyList())
            streams = emptyList()
            streamIndex = 0
            // Recently played means "since you tuned in", so a fresh tune starts
            // a fresh list.
            SongLog.clear(channel.id)
        }
        intent.value = Intent(station = station, wantsPlay = true)
        tuneJob = scope.launch {
            if (resolveStreams(engine, channel, station, quality)) {
                dataStore?.let { store -> withContext(Dispatchers.IO) { saveTuned(store, station) } }
            }
        }
    }

    /**
     * Resolves [channel]'s playlist at [quality] into mirror URLs and queues the
     * first one. Returns whether a stream was queued.
     */
    private suspend fun resolveStreams(
        engine: LightAudioPlayer,
        channel: Channel,
        station: TunedStation,
        quality: StreamQuality,
    ): Boolean {
        val playlist = channel.playlistFor(quality)
        if (playlist == null) {
            fail("That station has no streams right now.")
            return false
        }
        val urls = withContext(Dispatchers.IO) { withApi { it.resolveStreams(playlist) } }
            .getOrElse {
                fail(it.message ?: "Could not reach SomaFM.")
                return false
            }
        streams = urls
        streamIndex = 0
        queueCurrentStream(engine, station)
        return true
    }

    /**
     * Plays the selected station, or stops the stream if it's already playing.
     * Stopping ends the detached session but keeps the station selected, so it
     * can be played again.
     */
    fun togglePlayStop() {
        val engine = player ?: return
        val want = intent.value
        val station = want.station ?: return
        if (engine.isPlaying.value || (want.wantsPlay && want.failure == null)) {
            endSession(engine)
            return
        }
        intent.value = want.copy(wantsPlay = true, failure = null)
        if (streams.isNotEmpty()) {
            // Re-queue so playback starts at the live edge rather than from a
            // stale buffer.
            queueCurrentStream(engine, station)
        } else {
            // A station from an earlier session with no resolved mirrors:
            // re-resolve so we can start it fresh.
            tuneJob?.cancel()
            tuneJob = scope.launch { reconnect(engine, station) }
        }
    }

    /**
     * Re-resolves [station]'s stream and reconnects it, so playing it again
     * starts at the live edge. An unknown station falls back to resuming the
     * service's current queue.
     */
    private suspend fun reconnect(engine: LightAudioPlayer, station: TunedStation) {
        val channel = SOMA_STATIONS.firstOrNull { it.id == station.id }
        if (channel == null) {
            engine.play()
            return
        }
        val quality = dataStore?.let { withContext(Dispatchers.IO) { loadQuality(it) } } ?: StreamQuality.Default
        resolveStreams(engine, channel, station, quality)
    }

    /**
     * Ends the detached session: stops playback and clears the queue, so no
     * stream connection or buffer is left behind. The station stays selected so
     * it can be played again.
     */
    private fun endSession(engine: LightAudioPlayer) {
        tuneJob?.cancel()
        engine.stop()
        engine.setMediaQueue(emptyList())
        streams = emptyList()
        streamIndex = 0
        intent.update { it.copy(wantsPlay = false) }
    }

    /**
     * Drops the detached controller while the app is in the background.
     * Playback keeps going; [attach] reconnects and resumes mirroring.
     *
     * A detached controller is bound to the Activity that created it. If the
     * system destroys that Activity after a long pause (the media service keeps
     * the process alive), the framework forgets the binding, and releasing the
     * controller later crashes in `unbindService` with "Service not registered".
     * Releasing it here keeps every controller inside its Activity's lifetime.
     */
    fun detach() {
        tuneJob?.cancel()
        tuneJob = null
        mirror?.cancel()
        mirror = null
        _state.update { it.copy(song = null) }
        player?.release()
        player = null
    }

    /**
     * Disconnects this process from the playback service. Playback itself keeps
     * going; stop it first with [togglePlayStop] to end it.
     */
    fun release() {
        detach()
        streams = emptyList()
        streamIndex = 0
        intent.value = Intent()
        _state.value = RadioState()
    }

    private fun queueCurrentStream(engine: LightAudioPlayer, station: TunedStation) {
        val url = streams.getOrNull(streamIndex) ?: return
        Log.d(TAG, "tuning ${station.id} via $url")
        // Stop first. Re-queuing the same URL on a playing player would otherwise
        // reuse media3's still-buffered period (same media item UID) and resume
        // from where it left off. Stopping tears that buffer down so the stream
        // reconnects at the live edge.
        engine.stop()
        engine.setMediaQueue(
            listOf(
                LightAudioItem(
                    source = LightAudioSource.UrlSource(url),
                    metadata = LightMediaMetadata(title = station.title, artist = ARTIST),
                    id = station.id,
                ),
            ),
        )
        engine.play()
    }

    private fun onPlaybackError(error: LightAudioError) {
        val engine = player ?: return
        val want = intent.value
        val station = want.station ?: return
        Log.w(TAG, "playback error on mirror $streamIndex: ${error.kind} ${error.diagnostic}")
        // A stop, release, or already-reported failure can leave a stale error
        // behind; only a stream we still want can fail over or surface.
        if (!want.wantsPlay || want.failure != null) return
        if (error.kind == LightAudioErrorKind.Source && streamIndex + 1 < streams.size) {
            streamIndex++
            queueCurrentStream(engine, station)
            return
        }
        fail(errorMessage(error))
    }

    private fun fail(message: String) {
        intent.update { it.copy(wantsPlay = false, failure = message) }
    }

    private fun statusOf(want: Intent, isPlaying: Boolean, error: LightAudioError?): RadioStatus = when {
        want.failure != null -> RadioStatus.Failed(want.failure)
        isPlaying -> RadioStatus.Playing
        want.wantsPlay && error == null -> RadioStatus.Connecting
        want.station != null -> RadioStatus.Stopped
        else -> RadioStatus.Idle
    }

    private fun errorMessage(error: LightAudioError): String = when (error.kind) {
        LightAudioErrorKind.Source -> "Lost the stream. Check your connection and try again."
        LightAudioErrorKind.Unsupported -> "This stream format isn't supported. Try another quality."
        LightAudioErrorKind.Output -> "Couldn't open the speaker."
        LightAudioErrorKind.Unknown -> "Playback failed."
    }
}
