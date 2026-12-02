package com.sendspindroid.sendspin

import android.media.AudioAttributes
import android.media.AudioFormat
import android.os.Build
import android.media.AudioTrack
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import com.sendspindroid.logging.PlayerLog
import com.sendspindroid.sendspin.audio.AudioSink
import com.sendspindroid.sendspin.audio.AudioTrackSink
import com.sendspindroid.sendspin.protocol.SendSpinProtocol
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs

/**
 * Playback state machine for synchronized audio.
 *
 * Follows the Python reference implementation pattern for start gating and reanchoring.
 * This state machine ensures synchronized playback by controlling when audio starts
 * and handling sync errors gracefully.
 *
 * ## State Transition Table
 * ```
 * ┌─────────────────────┬─────────────────────┬─────────────────────────────────────────────────┐
 * │ From State          │ To State            │ Trigger / Condition                             │
 * ├─────────────────────┼─────────────────────┼─────────────────────────────────────────────────┤
 * │ INITIALIZING        │ WAITING_FOR_START   │ First audio chunk received in queueChunk()     │
 * │ WAITING_FOR_START   │ PLAYING             │ Queue head due at the write cursor             │
 * │                     │                     │ (handleStartGating)                            │
 * │ PLAYING             │ REANCHORING         │ Sync error > 500ms on consecutive readings     │
 * │                     │                     │ (triggerReanchor), or resume() after a pause   │
 * │ REANCHORING         │ PLAYING             │ Queue head due at the write cursor             │
 * │                     │                     │ (handleStartGating)                            │
 * │ PLAYING             │ INITIALIZING        │ Output ran dry with nothing queued, or it is   │
 * │                     │                     │ already past the start of a timestamp gap      │
 * │ Any State           │ INITIALIZING        │ stop(), clearBuffer() or enterIdle() called    │
 * └─────────────────────┴─────────────────────┴─────────────────────────────────────────────────┘
 * ```
 *
 * ## State Descriptions
 *
 * ### INITIALIZING
 * Initial state. Waiting for the first audio chunk and time synchronization.
 * No audio output occurs. Transitions to WAITING_FOR_START when first chunk arrives.
 *
 * ### WAITING_FOR_START
 * Start gating: the track is kept fed with silence until the queue head is
 * due at the write cursor, then the head is aligned to it in one shot (late
 * leading audio dropped, or silence padded). Waits for the time filter and
 * for a usable DAC timestamp first.
 *
 * ### PLAYING
 * Active synchronized playback with sample insert/drop corrections.
 * Audio is written to AudioTrack with:
 * - Sync error monitoring (Kalman filtered)
 * - Sample insertion (slow down) or dropping (speed up) to maintain sync
 * - 500ms startup grace period before corrections begin
 *
 * ### REANCHORING
 * Start gating again for the queue that is already there, after an error too
 * large to correct in place or a pause. The queue is kept, so only the audio
 * that went late is dropped; the track is flushed first when its audio is
 * late too. A reanchor that has not brought the error back in range blocks
 * another for 5 seconds, to prevent thrashing.
 */
/**
 * Default production [AudioSink] factory for [SyncAudioPlayer].
 *
 * Builds an [AudioTrack] with the same configuration that SyncAudioPlayer previously
 * constructed inline (USAGE_MEDIA / CONTENT_TYPE_MUSIC, MODE_STREAM,
 * PERFORMANCE_MODE_LOW_LATENCY) and wraps it in an [AudioTrackSink]. The
 * [bufferSize] is precomputed by the caller; this factory does not query
 * [AudioTrack.getMinBufferSize].
 *
 * Tests inject a FakeAudioSink instead via SyncAudioPlayer's `sinkFactory`
 * constructor parameter, allowing the player to run off-device without a real
 * AudioTrack.
 */
private fun defaultSinkFactory(
    sampleRate: Int,
    channels: Int,
    bitDepth: Int,
    bufferSize: Int,
): AudioSink {
    val channelConfig = when (channels) {
        1 -> AudioFormat.CHANNEL_OUT_MONO
        2 -> AudioFormat.CHANNEL_OUT_STEREO
        else -> throw IllegalArgumentException("Unsupported channel count: $channels")
    }
    val encoding = when (bitDepth) {
        16 -> AudioFormat.ENCODING_PCM_16BIT
        24 -> if (Build.VERSION.SDK_INT >= 31) {
            AudioFormat.ENCODING_PCM_24BIT_PACKED
        } else {
            throw IllegalStateException("24-bit PCM requires API 31+, device is API ${Build.VERSION.SDK_INT}")
        }
        32 -> if (Build.VERSION.SDK_INT >= 31) {
            AudioFormat.ENCODING_PCM_32BIT
        } else {
            throw IllegalStateException("32-bit PCM requires API 31+, device is API ${Build.VERSION.SDK_INT}")
        }
        else -> throw IllegalArgumentException("Unsupported bit depth: $bitDepth")
    }
    val bytesPerFrame = channels * (bitDepth / 8)
    val track = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(channelConfig)
                .setEncoding(encoding)
                .build()
        )
        .setBufferSizeInBytes(bufferSize)
        .setTransferMode(AudioTrack.MODE_STREAM)
        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        .build()
    return AudioTrackSink(track, bytesPerFrame)
}

enum class PlaybackState {
    /** Waiting for first audio chunk and time sync to be ready. */
    INITIALIZING,

    /** Start gating: waiting for the queue head to come due at the write cursor. */
    WAITING_FOR_START,

    /** Active synchronized playback with sample insert/drop corrections. */
    PLAYING,

    /** Start gating again for the queue already there, after a large sync error or a pause. */
    REANCHORING
}

/**
 * Callback interface for SyncAudioPlayer state changes.
 */
interface SyncAudioPlayerCallback {
    /**
     * Called when the playback state changes.
     */
    fun onPlaybackStateChanged(state: PlaybackState)
}

/**
 * Synchronized audio player for Sendspin protocol.
 *
 * Receives PCM audio chunks with server timestamps and plays them at the correct
 * client time using the Kalman-filtered time offset. Uses imperceptible sample
 * insert/drop for sync correction (no pitch changes).
 *
 * ## Sync Correction Strategy
 * Instead of rate adjustment (which causes audible pitch changes), we use sample
 * insert/drop which is completely imperceptible:
 * - Behind schedule: Drop frames to catch up (skip input samples)
 * - Ahead of schedule: Insert duplicate frames to slow down
 * - One 21us step per 20ms (0.1% speed change), closer together past +/-1ms
 *   as far as it takes to be back within 10s, up to the spec's 0.5%
 * - Past +/-50ms, more than that can bring back: one-shot resync instead
 * - At startup, after the output runs dry and past +/-500ms: start gating
 *
 * ## Architecture
 * ```
 * SendSpin ──┬── Audio chunks (timestamped) ──► SyncAudioPlayer
 *                  │                                        │
 *                  └── TimeFilter ◄─────────────────────────┘
 *                         │
 *                    serverToClient()
 * ```
 */
class SyncAudioPlayer(
    private val timeFilter: SendspinTimeFilter,
    private val sampleRate: Int = SendSpinProtocol.AudioFormat.SAMPLE_RATE,
    private val channels: Int = SendSpinProtocol.AudioFormat.CHANNELS,
    private val bitDepth: Int = SendSpinProtocol.AudioFormat.BIT_DEPTH,
    private val maxQueueSamples: Long = 0,  // 0 = unlimited; >0 caps queue to this many samples
    // Injectable monotonic clock for testability; production default is System.nanoTime().
    private val nowNs: () -> Long = { System.nanoTime() },
    // Injectable audio sink factory for testability; production default wraps AudioTrack.
    // The bufferSize parameter is precomputed (via AudioTrack.getMinBufferSize + multiplier)
    // and passed in rather than queried inside the factory.
    private val sinkFactory: (sampleRate: Int, channels: Int, bitDepth: Int, bufferSize: Int) -> AudioSink =
        ::defaultSinkFactory,
) {
    companion object {
        // Sync correction thresholds (microseconds), from the spec's suggested
        // strategy (roles/player/v1.md, "Sample deletion and insertion")
        private const val DEADBAND_THRESHOLD_US = 100L          // 100us - no correction needed
        private const val ACCURACY_FLOOR_US = 1_000L            // 1ms - an error past it is brought back in RECOVERY_US
        private const val SNAP_THRESHOLD_US = 50_000L           // 50ms - more than the speed cap brings back in that time

        // Soft correction: one step of CORRECTION_STEP_US of audio (1 frame at
        // 48kHz) every CORRECTION_INTERVAL_US. 21us per 20ms is a 0.1% speed
        // change and corrects 1ms of error per second. An error that this
        // would not bring back within RECOVERY_US gets the steps closer
        // together, up to the spec's +/-0.5% over any 150ms ("Correction
        // Quality"): MAX_CORRECTION_US of steps per SPEED_WINDOW_US.
        private const val CORRECTION_STEP_US = 21L
        private const val CORRECTION_INTERVAL_US = 20_000L
        private const val RECOVERY_US = 9_000_000L              // of the 10s, the rest is for noticing and for drift
        private const val SPEED_WINDOW_US = 150_000L
        private const val MAX_CORRECTION_US = 750L

        // Startup grace period - no corrections until timing stabilizes (Windows SDK: 500ms)
        private const val STARTUP_GRACE_PERIOD_US = 500_000L    // 500ms grace period

        // Buffer configuration
        private const val BUFFER_SIZE_MULTIPLIER = 4  // Multiplier for minimum buffer size

        // An AudioTimestamp older than this means the track has stalled (underrun)
        private const val TIMESTAMP_MAX_AGE_US = 100_000L

        // An error this large is not corrected in place: the queue goes back
        // through start gating once this many consecutive readings agree, so a
        // single bad timestamp cannot cause it.
        private const val REANCHOR_THRESHOLD_US = 500_000L
        private const val REANCHOR_CONFIRM_READINGS = 2

        // With nothing queued, the output counts as run dry once less than this
        // is left ahead of the playback head, where the mixer reads
        private const val DRY_AHEAD_US = 10_000L

        // The least the track itself holds ahead of its playback head, where
        // the mixer reads, whatever the timestamp counts below it; after the
        // output ran dry, all the silence the keepalive keeps there
        private const val TRACK_CUSHION_US = 50_000L

        // DAC-position-aware startup alignment
        private const val TARGET_PENDING_US = 250_000L      // 250ms target write-to-DAC distance
        private const val PENDING_TOL_US = 50_000L           // 50ms pacing tolerance
        private const val START_PAD_MAX_US = 20_000L         // start once the head chunk is due within 20ms
        private const val TIMESTAMP_STABLE_READS = 3         // consecutive valid getTimestamp() reads
        // How long start gating waits for a usable timestamp before starting
        // without one. On the T901 tablet the first usable timestamp came 32-106ms
        // after a flush and 152ms after a new track's first write (62 flushes
        // and starts); this is about three times the slowest.
        private const val TIMESTAMP_WAIT_MAX_US = 500_000L
        private const val REANCHOR_COOLDOWN_US = 5_000_000L // 5 second cooldown between reanchors

        // Silence keepalive: write silence when pending-to-DAC drops below this threshold
        private const val SILENCE_KEEPALIVE_THRESHOLD_US = 200_000L  // 200ms

        // Playback loop timing (milliseconds)
        private const val STATE_POLL_DELAY_MS = 10L   // Polling interval during state transitions
        private const val BUFFER_EMPTY_DELAY_MS = 5L  // Short delay when buffer is empty

        // Gap/overlap detection
        private const val GAP_THRESHOLD_US = 10_000L  // 10ms minimum gap before filling with silence
        // A gap is filled in pieces no longer than this, so pacing and a clear
        // still apply while it plays, and with no more than the cap in all;
        // beyond that the sync error realigns the next audio.
        private const val GAP_FILL_PIECE_US = 100_000L
        private const val MAX_GAP_FILL_US = 5_000_000L
        private const val DISCONTINUITY_THRESHOLD_US = 100_000L  // 100ms gap indicates discontinuity (for logging)

        // Logging and diagnostics
        private const val DAC_PACING_LOG_INTERVAL_US = 10_000_000L  // Log DAC pacing stats every 10 seconds

        // Stuck-state watchdog: detects when the state machine wedges in a
        // non-PLAYING state while chunks are arriving (diagnostic only).
        private const val STUCK_STATE_WARNING_US = 5_000_000L         // 5s
        private const val STUCK_STATE_WARNING_INTERVAL_US = 10_000_000L  // 10s between warnings

        // Coroutine cancellation. Best-effort wait after scope.cancel(); the
        // worst case is bounded by a single AudioTrack.write() duration (one
        // chunk, ~20 ms at 48 kHz), so 250 ms is comfortably above the typical
        // exit latency and well below Android's 5 s ANR threshold for main.
        private const val PLAYBACK_LOOP_CANCEL_TIMEOUT_MS = 250L
    }

    /**
     * Timestamped audio chunk waiting to be played.
     */
    private data class AudioChunk(
        val serverTimeMicros: Long,
        val pcmData: ByteArray,
        val sampleCount: Int
    )

    // Dedicated audio thread for the playback write loop.
    //
    // The write loop owns every blocking AudioTrack.write() call, the
    // System.nanoTime()-based sync error computation, and the sample
    // insert/drop corrector. Running it on a shared pool (Dispatchers.Default)
    // at normal priority leaves it vulnerable to background CPU throttling:
    // display-pipeline suspend / big.LITTLE migration / thermal DVFS can delay
    // the coroutine past AudioTrack's DAC deadline, causing underruns and
    // phantom sync drift that the corrector then chases.
    //
    // A HandlerThread constructed with THREAD_PRIORITY_URGENT_AUDIO stays on
    // the audio-class cpuset across foreground/background transitions, which
    // is exactly what AudioTrack MODE_STREAM push-model playback needs.
    //
    // Thread-level lifecycle: created once per SyncAudioPlayer instance, quit
    // in release() after the final coroutine drains. Safe because only one
    // coroutine is ever launched into the scope (the main playback loop), so
    // serializing through a single Looper cannot starve siblings.
    private val audioThread: HandlerThread =
        HandlerThread("SendSpinAudio", Process.THREAD_PRIORITY_URGENT_AUDIO).apply { start() }
    private val audioDispatcher: CoroutineDispatcher =
        Handler(audioThread.looper).asCoroutineDispatcher("SendSpinAudioDispatcher")

    // Coroutine scope for playback - recreated for each playback session
    private var scope: CoroutineScope? = null
    private var playbackJob: Job? = null

    // Guards the chunk queue with its sample count, the gap/overlap cursor,
    // the playback state and resetRequested, which the decode thread, the main
    // thread and the audio thread all touch. Everything else that changes
    // during playback belongs to the audio thread alone.
    private val stateLock = ReentrantLock()

    // Flag to track if release() has been called
    private val isReleased = AtomicBoolean(false)

    // Audio output
    private var audioSink: AudioSink? = null
    private val isPlaying = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)

    // Raised by clearQueueAndRequestReset() and resume(); the playback loop
    // answers it with resetPlayback() before it touches the track or the queue
    // again. The track is flushed and the sync state reset there, on the
    // thread that writes and measures.
    @Volatile private var resetRequested = false
    @Volatile private var pausedAtUs: Long = 0L  // Timestamp when pause() was called, for long-pause detection

    // Playback state machine (from Python reference)
    @Volatile private var playbackState = PlaybackState.INITIALIZING
    @Volatile private var stateCallback: SyncAudioPlayerCallback? = null
    private var scheduledStartLoopTimeUs: Long? = null   // When to start in loop time
    private var firstServerTimestampUs: Long? = null     // First chunk's server timestamp
    private var lastReanchorTimeUs: Long = 0             // Cooldown tracking for reanchor
    // A reading back under REANCHOR_THRESHOLD_US since the last reanchor. The
    // cooldown holds a reanchor back only while the previous one has not
    // settled, so a new step after a realignment that worked is not left
    // uncorrected. Audio thread only.
    private var reanchorSettled = true

    // DAC timestamp stability tracking for start gating
    private var consecutiveValidTimestamps = 0       // counts consecutive valid getTimestamp() reads
    private var dacTimestampsStable = false           // true once TIMESTAMP_STABLE_READS reached; start gating only
    private var lastUsableTimestampAtUs = 0L          // last usable read, or the start/flush since which there was none
    private var lastCountedTimestampNs = Long.MIN_VALUE  // timestamp behind the last read counted as valid
    private var lastDacTimestampNs = Long.MIN_VALUE   // timestamp behind the last dacTimeOfNextWriteUs() value

    // After the output has run dry the keepalive keeps only a small cushion,
    // TRACK_CUSHION_US ahead of the playback head, so audio arriving just
    // in time is placed on time instead of behind 200 ms of silence and
    // dropped as late. Measured at the head, not by the timestamp: that also
    // counts the latency below the mixer, which on Bluetooth is more than the
    // cushion, and the track would starve. Audio thread only.
    private var postDryCushion = false

    // Whether the last loop iteration was PLAYING: leaving it without a reset
    // (the output ran dry, or a gap already passed) has to start the timestamp
    // checks of start gating over. Audio thread only.
    private var loopWasPlaying = false

    // DAC-aware alignment wait: rate-limit the per-iteration "waiting for alignment"
    // log so a 2-12s wait emits ~3-13 lines instead of 200-1200. Entry log fires once
    // when we first enter alignment wait; progress logs fire at 1s intervals while
    // still waiting; exit log fires when alignment completes. Both fields reset to 0L
    // on successful transition to PLAYING so the next alignment wait emits fresh logs.
    @Volatile private var alignmentWaitStartedAtUs: Long = 0L
    @Volatile private var alignmentWaitLastLoggedUs: Long = 0L

    private var lastDacPacingLogTimeUs: Long = 0         // Rate limiting for DAC pacing diagnostics

    // Chunk queue
    private val chunkQueue = ConcurrentLinkedQueue<AudioChunk>()
    private val totalQueuedSamples = AtomicLong(0)
    private var queueCapDrops = 0  // Counter for capacity-based drops (diagnostics)

    // Sync tracking
    private var lastChunkServerTime = 0L

    // Sync error tracking
    private val totalFramesWritten = AtomicLong(0)  // Total frames written to AudioTrack

    // Playback position tracking (in server timeline)
    // Tracks where we've written up to in the server timeline (input side).
    // Advanced in playChunkWithCorrection based on input frames consumed.
    // Used for stats/UI display only; NOT used in sync error calculation.
    @Volatile private var serverTimelineCursor = 0L
    private var serverTimelineCursorRemainder = 0L  // Sub-microsecond accumulator for precision

    // ========================================================================
    // Sync Error Tracking
    // ========================================================================
    //
    // Sync error = server time at which a chunk will reach the DAC, minus the
    // chunk's own server timestamp. See updateSyncError().
    //
    // Sign convention:
    //   Positive = audio reaches the DAC late  -> need DROP
    //   Negative = audio reaches the DAC early -> need INSERT
    //
    private var playbackStartTimeUs = 0L          // When playback started (for stats display)
    private var startTimeCalibrated = false       // Has a sync error been measured since playback (re)started?
    private var samplesReadSinceStart = 0L        // Total samples consumed since playback started
    @Volatile private var syncErrorUs = 0L        // Current sync error (for display)

    // Why the output is silenced; audible only when empty. Written on the main thread.
    @Volatile private var muteReasons: Set<MuteReason> = emptySet()

    // Gain on the track while not muted (see setVolume). Written on the main thread.
    @Volatile private var trackGain = 1f

    // 2D Kalman filter for sync error smoothing (tracks offset + drift)
    private val syncErrorFilter = SyncErrorFilter.forDacSyncError()

    // Sample insert/drop correction state
    private val correctionFrames = maxOf(1, ((CORRECTION_STEP_US * sampleRate + 500_000) / 1_000_000).toInt())
    private val correctionIntervalFrames = ((CORRECTION_INTERVAL_US * sampleRate) / 1_000_000).toInt()

    // The closest the steps may come: the window of the speed limit shared out
    // among the steps that fit in it, rounded up so no window holds one more.
    // That is in frames played; a drop takes its own frames off what is read.
    private val minCorrectionIntervalFrames = run {
        val windowFrames = (SPEED_WINDOW_US * sampleRate / 1_000_000).toInt()
        val steps = maxOf(1, (MAX_CORRECTION_US * sampleRate / 1_000_000).toInt() / correctionFrames)
        (windowFrames + steps - 1) / steps + correctionFrames
    }
    private var correctionEveryFrames = correctionIntervalFrames  // Spacing of the steps now
    private var insertEveryNFrames: Int = 0      // Duplicating a frame every N frames (slow down), 0 = off
    private var dropEveryNFrames: Int = 0        // Dropping a frame every N frames (speed up), 0 = off
    private var framesSinceCorrection: Int = 0   // Frames written since the last correction slot
    private var snapDropFrames: Long = 0         // One-shot resync: leading frames still to drop
    private var startSnapPending = true          // The start's own error has yet to be judged (see updateSyncError)
    private var largeErrorReadings = 0           // Consecutive readings past REANCHOR_THRESHOLD_US, each its own timestamp
    private var largeErrorTimestampNs = Long.MIN_VALUE  // Timestamp the last of them came from

    // Startup grace period tracking (Windows SDK style)
    // No corrections applied until STARTUP_GRACE_PERIOD_US after entering PLAYING state
    private var playingStateEnteredAtUs = 0L     // When we transitioned to PLAYING state

    // Statistics - @Volatile because written from playback loop / WebSocket thread
    // and read from main thread via getStats()
    @Volatile private var chunksReceived = 0L
    @Volatile private var chunksPlayed = 0L
    @Volatile private var chunksDropped = 0L
    @Volatile private var syncCorrections = 0L
    @Volatile private var framesInserted = 0L
    @Volatile private var framesDropped = 0L
    @Volatile private var reanchorCount = 0L        // Count of reanchor events
    @Volatile private var bufferUnderrunCount = 0L  // Count of times queue was empty during playback

    // Stuck-state watchdog: tracks when a non-PLAYING state was first entered.
    // Used by the stats logger to surface state-machine deadlocks.
    private var stuckStateEnteredAtUs: Long = 0L
    private var lastObservedState: PlaybackState = PlaybackState.INITIALIZING
    private var lastStuckWarningAtUs: Long = 0L

    // Gap/overlap handling (from Python reference)
    private var expectedNextTimestampUs: Long? = null  // Expected server timestamp of next chunk
    private var gapsFilled = 0L           // Count of gaps filled with silence
    private var gapSilenceMs = 0L         // Total milliseconds of silence inserted
    private var overlapsTrimmed = 0L      // Count of overlaps trimmed
    private var overlapTrimmedMs = 0L     // Total milliseconds of audio trimmed

    // Bytes per sample (e.g., 2 channels * 2 bytes = 4 bytes per sample frame)
    val bytesPerFrame = channels * (bitDepth / 8)

    // Pre-allocated silence buffer for the keepalive (10ms at sample rate).
    // Avoids allocating a new ByteArray on every iteration of the hot audio loop (~100 alloc/sec).
    private val silenceFrameCount = sampleRate / 100  // 10ms of silence
    private val silenceBuffer = ByteArray(silenceFrameCount * bytesPerFrame)

    // Microseconds per sample frame
    private val microsPerSample = 1_000_000.0 / sampleRate

    /**
     * Initialize the audio player with the specified format.
     */
    fun initialize() {
        if (isReleased.get()) {
            PlayerLog.Audio.e("Cannot initialize - player has been released")
            return
        }

        stateLock.withLock {
            if (audioSink != null) {
                PlayerLog.Audio.w("Already initialized")
                return
            }
        }

        val channelConfig = when (channels) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            else -> {
                PlayerLog.Audio.e("Unsupported channel count: $channels")
                return
            }
        }

        val encoding = when (bitDepth) {
            16 -> AudioFormat.ENCODING_PCM_16BIT
            24 -> if (Build.VERSION.SDK_INT >= 31) {
                AudioFormat.ENCODING_PCM_24BIT_PACKED
            } else {
                PlayerLog.Audio.e("24-bit PCM requires API 31+, device is API ${Build.VERSION.SDK_INT}")
                return
            }
            32 -> if (Build.VERSION.SDK_INT >= 31) {
                AudioFormat.ENCODING_PCM_32BIT
            } else {
                PlayerLog.Audio.e("32-bit PCM requires API 31+, device is API ${Build.VERSION.SDK_INT}")
                return
            }
            else -> {
                PlayerLog.Audio.e("Unsupported bit depth: $bitDepth")
                return
            }
        }

        // Calculate minimum buffer size
        val minBufferSize = AudioTrack.getMinBufferSize(sampleRate, channelConfig, encoding)
        // Use larger buffer for scheduling headroom
        val bufferSize = maxOf(minBufferSize * BUFFER_SIZE_MULTIPLIER, sampleRate * bytesPerFrame) // ~1 second

        try {
            audioSink = sinkFactory(sampleRate, channels, bitDepth, bufferSize)
            if (muteReasons.isNotEmpty() || trackGain != 1f) applyGain()

            PlayerLog.Audio.i("AudioTrack initialized: ${sampleRate}Hz, ${channels}ch, ${bitDepth}bit, buffer=${bufferSize}bytes")
        } catch (e: Exception) {
            PlayerLog.Audio.e("Failed to create AudioTrack", e)
        }
    }

    /**
     * Start playback.
     *
     * This method is thread-safe and handles rapid start/stop cycles by ensuring
     * any existing coroutine scope is fully cancelled before creating a new one.
     */
    fun start() {
        if (isReleased.get()) {
            PlayerLog.Audio.e("Cannot start - player has been released")
            return
        }

        // Phase 1: Under lock, capture old playback loop refs and check preconditions
        val captured = stateLock.withLock {
            if (isPlaying.get()) {
                PlayerLog.Audio.w("Already playing")
                return
            }

            if (audioSink == null) {
                PlayerLog.Audio.e("AudioTrack not initialized")
                return
            }

            // Capture and clear old playback loop references while holding the lock.
            // The actual cancellation/join happens outside the lock to avoid deadlock.
            captureAndClearPlaybackLoop()
        }

        // Phase 2: Outside lock - cancel old scope and wait for coroutine to finish.
        // Safe because references were already nulled under the lock, so no other
        // thread can see or interact with the old scope/job.
        awaitPlaybackLoopCancellation(captured)

        // Phase 3: Re-acquire lock to set up new playback state
        stateLock.withLock {
            // Re-check preconditions after re-acquiring lock - another thread may
            // have called start() or release() while we were awaiting cancellation
            if (isPlaying.get() || isReleased.get()) {
                PlayerLog.Audio.w("State changed during playback loop cancellation - aborting start")
                return
            }

            val track = audioSink
            if (track == null) {
                PlayerLog.Audio.e("AudioTrack was released during playback loop cancellation")
                return
            }

            // Defensive check: scope should be null after capture+await
            if (scope != null) {
                PlayerLog.Audio.e("BUG: Scope was not null after cancellation - forcing cleanup")
                scope?.cancel()
                scope = null
            }

            // Create a new scope for this playback session
            // Using SupervisorJob so child failures don't cancel the scope.
            // Dispatcher is backed by a dedicated HandlerThread running at
            // THREAD_PRIORITY_URGENT_AUDIO so the write loop keeps its audio
            // deadline even when the app is backgrounded.
            scope = CoroutineScope(SupervisorJob() + audioDispatcher)

            isPlaying.set(true)
            isPaused.set(false)
            lastUsableTimestampAtUs = nowNs() / 1000
            track.play()

            // Start the playback loop
            startPlaybackLoop()

            PlayerLog.Audio.i("Playback started")
        }
    }

    /**
     * Pause playback.
     *
     * Pausing the AudioTrack stops the audio immediately. What is still in
     * the track is not flushed here: the playback loop may be in the middle
     * of a write, and it flushes itself before anything plays again
     * ([resume] and [clearBuffer] both ask it to start over).
     * The chunk-level queue is preserved for seamless resume.
     */
    fun pause() {
        stateLock.withLock {
            isPaused.set(true)
            pausedAtUs = nowNs() / 1000
            audioSink?.pause()
            PlayerLog.Audio.d("Playback paused")
        }
    }

    /**
     * Resume playback.
     *
     * Resets sync state that becomes stale during pause:
     * - DAC calibrations (System.nanoTime() continues advancing during pause)
     * - Sync error filter (pre-pause error is no longer relevant)
     * - Correction schedule (start fresh)
     * - Grace period (allow sync to stabilize after resume)
     *
     * For long pauses (>5 seconds), clears the buffer and reinitializes
     * since buffered chunks will be too stale.
     */
    fun resume() {
        stateLock.withLock {
            if (!isPaused.get()) {
                // A clearBuffer() may already have ended the pause. The track
                // can still be paused then, holding audio from before it: the
                // playback loop flushes it and sets it playing, not this.
                PlayerLog.Audio.d("resume() called but not paused - ignoring")
                return@withLock
            }

            val nowUs = nowNs() / 1000
            val pauseDurationUs = nowUs - pausedAtUs
            val LONG_PAUSE_THRESHOLD_US = 5_000_000L  // 5 seconds

            if (pauseDurationUs > LONG_PAUSE_THRESHOLD_US) {
                PlayerLog.Audio.d("Long pause detected (${pauseDurationUs / 1000}ms) - clearing stale buffer")
                // Clear buffer and let it refill from server
                clearQueueAndRequestReset()
            }

            // The track still holds audio from before the pause and the sync
            // state from then is stale. The playback loop flushes the track,
            // starts both over and only then sets it playing again, so none
            // of the old audio is heard.
            resetRequested = true

            // What is queued went late during the pause: start gating places
            // it again instead of the loop writing it straight on.
            if (playbackState == PlaybackState.PLAYING) realignQueue()

            // Reset grace period to allow sync to stabilize after resume
            playingStateEnteredAtUs = nowUs

            isPaused.set(false)
            PlayerLog.Audio.d("Playback resumed after ${pauseDurationUs / 1000}ms pause - sync state reset")
        }
    }

    /**
     * Set the gain on the track, 0.0 to 1.0, on top of the device volume.
     *
     * Volume is mostly the device's STREAM_MUSIC index, so the hardware keys
     * work; this is what is left between the index and the volume asked for.
     * A mute still silences the output whatever the gain.
     *
     * Main thread only.
     */
    fun setVolume(volume: Float) {
        trackGain = volume.coerceIn(0f, 1f)
        applyGain()
    }

    /** Why the output is muted. The reasons are independent; any one silences it. */
    enum class MuteReason {
        /** The player's `muted` state (server or user); the only one reported in client/state. */
        PLAYER,
        /**
         * The clock filter has lost the convergence it had: muted until it is
         * back, while the audio keeps draining in sync. A local policy; the
         * spec has no state for it.
         */
        SYNC,
        /** Another app has the audio output (focus loss or output disconnect). */
        INTERRUPTION,
        /** The host is listening for speech, e.g. after a wake word. */
        VOICE,
    }

    /**
     * Mute or un-mute the output for one [reason]. Mute is AudioTrack gain, not
     * device volume, so the two stay independent: "a volume change ... MUST NOT
     * clear the mute state". It takes effect immediately and audio keeps
     * draining in sync while muted, so un-muting is exactly in time.
     *
     * Main thread only.
     */
    fun setMuted(reason: MuteReason, muted: Boolean) {
        muteReasons = if (muted) muteReasons + reason else muteReasons - reason
        applyGain()
        PlayerLog.Audio.i("Mute $reason=$muted, muted by $muteReasons")
    }

    private fun applyGain() {
        audioSink?.setVolume(if (muteReasons.isEmpty()) trackGain else 0f)
    }

    /**
     * Stop playback and clear buffers.
     *
     * This method is thread-safe and can be called from any thread.
     * It will wait for the playback loop to finish before returning.
     */
    fun stop() {
        // Phase 1: Under lock, signal stop and capture playback loop references
        val captured = stateLock.withLock {
            // Signal the playback loop to stop
            isPlaying.set(false)
            isPaused.set(false)

            // Capture and clear playback loop references while holding the lock
            captureAndClearPlaybackLoop()
        }

        // Phase 2: Outside lock - cancel scope and wait for coroutine to finish.
        // The isPlaying=false signal causes the loop's while condition to exit,
        // and scope.cancel() ensures prompt cancellation of any suspend points.
        awaitPlaybackLoopCancellation(captured)

        // Phase 3: Re-acquire lock for AudioTrack and state cleanup
        stateLock.withLock {
            // Now safe to manipulate AudioTrack - playback loop has stopped
            audioSink?.stop()
            audioSink?.flush()

            // A loop started again resets before anything else
            clearQueueAndRequestReset()

            PlayerLog.Audio.i("Playback stopped")
        }
    }

    /**
     * Enter idle mode: reset sync state but keep AudioTrack alive and writing silence.
     *
     * Used when the stream ends but the server is still connected. The playback loop
     * continues in INITIALIZING state, writing silence to keep DAC timestamps warm
     * for the next stream start.
     *
     * This method is thread-safe and can be called from any thread.
     */
    fun enterIdle() {
        stateLock.withLock {
            PlayerLog.Audio.i("[cmd-trace] T4 enterIdle ts=${nowNs() / 1_000_000} thread=${Thread.currentThread().name}")

            // NOTE: Do NOT stop AudioTrack or cancel playback loop.
            // The loop will continue in INITIALIZING state, writing silence
            // to keep DAC timestamps warm.
            clearQueueAndRequestReset()

            PlayerLog.Audio.i("Entered idle mode - continuing silence for DAC keepalive")
        }
    }

    /**
     * Drop all queued audio and have the playback loop start over.
     *
     * Safe from any thread: it touches only what [stateLock] guards and
     * raises [resetRequested]. The flush and the reset of everything the
     * audio thread owns are [resetPlayback], on that thread.
     */
    private fun clearQueueAndRequestReset() {
        stateLock.withLock {
            // Raised before the queue is emptied, so the loop never takes an
            // emptied queue for an underrun.
            resetRequested = true

            chunkQueue.clear()
            totalQueuedSamples.set(0)

            // Reset gap/overlap tracking
            expectedNextTimestampUs = null
            lastChunkServerTime = 0L

            // Reset playback state machine
            setPlaybackState(PlaybackState.INITIALIZING)
            scheduledStartLoopTimeUs = null
            firstServerTimestampUs = null
            playingStateEnteredAtUs = 0L  // Reset grace period
        }
    }

    /**
     * Send what is queued back through start gating, which drops the audio
     * that has gone late and waits for audio that is early ("Large errors and
     * startup"). Unlike a clear, nothing queued is discarded: the server does
     * not send it again. Whether the track is flushed first is the caller's
     * choice, made by raising [resetRequested].
     *
     * Caller holds [stateLock].
     */
    private fun realignQueue() {
        val head = chunkQueue.peek()
        firstServerTimestampUs = head?.serverTimeMicros
        scheduledStartLoopTimeUs = head?.let { timeFilter.serverToClient(it.serverTimeMicros) }
        setPlaybackState(if (head == null) PlaybackState.INITIALIZING else PlaybackState.REANCHORING)
    }

    /**
     * Flush the track and start everything measured from it over.
     *
     * Audio thread only, called from the playback loop when [resetRequested]
     * is set: a flush here cannot land in the middle of a write, and nothing
     * is reset while the loop is using it.
     */
    private fun resetPlayback() {
        // The flush restarts the track's frame position from zero
        totalFramesWritten.set(0)
        val track = audioSink
        if (track != null) {
            try {
                track.pause()
                track.flush()
                // The mixer reads the track as soon as it plays: set playing
                // empty, it underruns until the first write.
                writeSilence(track, (TRACK_CUSHION_US * sampleRate) / 1_000_000)
                // A pause or another clear can have come in meanwhile. The
                // resume, or the next reset, sets the track playing then: a
                // paused one would run dry, the loop no longer feeding it.
                stateLock.withLock {
                    if (!isPaused.get() && !resetRequested) track.play()
                }
            } catch (e: IllegalStateException) {
                PlayerLog.Audio.w("Failed to flush AudioTrack", e)
            }
        }

        // Reset DAC timestamp stability tracking so it re-warms
        consecutiveValidTimestamps = 0
        dacTimestampsStable = false
        lastUsableTimestampAtUs = nowNs() / 1000
        lastCountedTimestampNs = Long.MIN_VALUE
        lastDacPacingLogTimeUs = 0L
        postDryCushion = false
        loopWasPlaying = false

        // Reset sync error tracking
        serverTimelineCursor = 0L
        serverTimelineCursorRemainder = 0L
        playbackStartTimeUs = 0L
        startTimeCalibrated = false
        samplesReadSinceStart = 0L
        syncErrorUs = 0L
        syncErrorFilter.reset()
        largeErrorReadings = 0
        largeErrorTimestampNs = Long.MIN_VALUE

        // Reset sample insert/drop correction state
        insertEveryNFrames = 0
        dropEveryNFrames = 0
        snapDropFrames = 0
    }

    /**
     * Check if this player's format matches the given parameters.
     *
     * Used to determine if the player can be reused for a new stream
     * without tearing down the AudioTrack (preserving DAC timestamp warmth).
     */
    fun matchesFormat(sr: Int, ch: Int, bd: Int): Boolean =
        sr == sampleRate && ch == channels && bd == bitDepth

    /**
     * Capture playback loop references and clear them atomically.
     *
     * Must be called while holding stateLock. Returns a pair of (scope, job) that
     * the caller must pass to [awaitPlaybackLoopCancellation] OUTSIDE the lock.
     *
     * Splitting capture (under lock) from await (outside lock) prevents deadlock:
     * the playback loop may call setPlaybackState() which acquires stateLock, so
     * we must not hold stateLock while waiting for the loop to finish.
     */
    private fun captureAndClearPlaybackLoop(): Pair<CoroutineScope?, Job?> {
        val currentScope = scope
        val job = playbackJob

        // Clear references immediately to prevent race conditions where a new
        // start() call could see stale references
        playbackJob = null
        scope = null

        return Pair(currentScope, job)
    }

    /**
     * Cancel the playback scope and wait for the job to complete.
     *
     * MUST be called OUTSIDE stateLock to avoid deadlock. The playback loop
     * coroutine may be blocked on stateLock (e.g. inside setPlaybackState()),
     * so holding the lock here would create a deadlock cycle:
     *   main thread holds stateLock -> wait for coroutine
     *   coroutine waits for stateLock -> deadlock
     *
     * Uses a [CountDownLatch] + [Job.invokeOnCompletion] instead of
     * `runBlocking { job.join() }`. The scope cancel is the actual cleanup
     * mechanism; this wait only exists so subsequent phases of stop()/release()
     * can touch the AudioTrack without racing the loop's final write. A bare
     * JVM latch avoids spinning up a new coroutine event loop on the caller
     * thread for a single await.
     */
    private fun awaitPlaybackLoopCancellation(scopeAndJob: Pair<CoroutineScope?, Job?>) {
        val (currentScope, job) = scopeAndJob

        if (currentScope == null) {
            return
        }

        // Cancel the scope first - this cancels ALL coroutines in the scope,
        // not just the playback job. This is safer than cancelling individual jobs.
        currentScope.cancel()

        // Wait for the job to complete if it was active
        if (job != null && job.isActive) {
            val latch = CountDownLatch(1)
            job.invokeOnCompletion { latch.countDown() }
            try {
                if (!latch.await(PLAYBACK_LOOP_CANCEL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    PlayerLog.Audio.w("Playback loop did not stop within timeout - scope was cancelled, coroutines will be cleaned up")
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                PlayerLog.Audio.w("Interrupted while waiting for playback loop to stop", e)
            }
        }

        PlayerLog.Audio.v("Playback loop cancelled and cleaned up")
    }

    /**
     * Release all resources.
     *
     * After calling this method, the player cannot be reused.
     * This method is idempotent and thread-safe.
     */
    fun release() {
        if (isReleased.getAndSet(true)) {
            PlayerLog.Audio.w("Already released")
            return
        }

        // Phase 1: Under lock, signal stop and capture playback loop references
        val captured = stateLock.withLock {
            isPlaying.set(false)
            isPaused.set(false)

            // Capture and clear playback loop references while holding the lock
            captureAndClearPlaybackLoop()
        }

        // Phase 2: Outside lock - cancel scope and wait for coroutine to finish
        awaitPlaybackLoopCancellation(captured)

        // Quit the audio HandlerThread only after the playback coroutine has
        // drained off its Looper. Quitting earlier would orphan pending
        // messages and risk IllegalStateException on subsequent post().
        audioThread.quitSafely()

        // Phase 3: Re-acquire lock for final resource cleanup
        stateLock.withLock {
            // Release AudioTrack
            try {
                audioSink?.stop()
            } catch (e: IllegalStateException) {
                // AudioTrack may already be stopped
                PlayerLog.Audio.v("AudioTrack already stopped during release")
            }
            audioSink?.release()
            audioSink = null

            // Clear all buffers and state
            chunkQueue.clear()
            totalQueuedSamples.set(0)
            stateCallback = null

            PlayerLog.Audio.i("Released")
        }
    }

    /**
     * Clear the audio buffer (called on stream/clear or seek).
     *
     * This method is thread-safe: it empties the queue and leaves the flush
     * and the reset of the sync state to the playback loop.
     */
    fun clearBuffer() {
        if (isReleased.get()) {
            PlayerLog.Audio.w("Cannot clear buffer - player has been released")
            return
        }

        stateLock.withLock {
            PlayerLog.Audio.i("[cmd-trace] T4 clearBuffer ts=${nowNs() / 1_000_000} thread=${Thread.currentThread().name}")

            // Reset paused state - we're starting a fresh stream (e.g., after seek)
            // This ensures playback loop will process new chunks even if we were paused.
            // The loop's reset flushes the track and sets it playing again.
            isPaused.set(false)

            // Note: lastReanchorTimeUs is NOT reset to maintain cooldown across clears
            clearQueueAndRequestReset()

            PlayerLog.Audio.d("Buffer cleared, state=$playbackState")
        }
    }

    /**
     * Whether [samples] more fit under the queue cap. The decoder waits on this
     * so the cap never evicts: evicting drops the oldest chunks, the ones due next.
     */
    fun hasRoomFor(samples: Long): Boolean =
        maxQueueSamples <= 0 || totalQueuedSamples.get() + samples <= maxQueueSamples

    /**
     * Evict oldest chunks from the queue if adding [newSamples] would exceed the
     * capacity limit. Only active when [maxQueueSamples] > 0.
     */
    private fun evictIfOverCapacity(newSamples: Long) {
        if (maxQueueSamples <= 0) return
        while (totalQueuedSamples.get() + newSamples > maxQueueSamples) {
            val evicted = chunkQueue.poll() ?: break
            totalQueuedSamples.addAndGet(-evicted.sampleCount.toLong())
            queueCapDrops++
            if (queueCapDrops % 100 == 1) {
                PlayerLog.Audio.w("Queue capacity limit reached ($maxQueueSamples samples), " +
                    "dropping oldest chunks (total drops: $queueCapDrops)")
            }
        }
    }

    /**
     * Queue an audio chunk for playback.
     *
     * Handles gaps and overlaps in the audio stream following the Python reference:
     * - Gaps: Insert silence to fill gaps larger than GAP_THRESHOLD_US
     * - Overlaps: Trim the start of chunks that overlap with already-queued audio
     *
     * @param serverTimeMicros Server timestamp when this audio should play
     * @param pcmData Raw PCM audio data
     * @param stillCurrent Whether the chunk still belongs to the current
     *   stream. Asked with [stateLock] held, the lock a clear takes, so the
     *   answer cannot go stale before the chunk is queued: a chunk that
     *   passes is queued before any later clear, which removes it.
     */
    fun queueChunk(serverTimeMicros: Long, pcmData: ByteArray, stillCurrent: () -> Boolean = { true }) {
        if (isReleased.get()) return
        stateLock.withLock {
            if (!stillCurrent()) return
            chunksReceived++

            // Queued whether or not the clock is synchronised yet: the timestamps
            // are server time, and start gating waits for the time filter.
            processChunk(serverTimeMicros, pcmData)
        }
    }

    /**
     * Process a single audio chunk (internal implementation).
     * Handles gap/overlap detection and state machine transitions.
     *
     * Called from the decode thread, with [stateLock] held for the whole
     * chunk: it is queued either entirely before a concurrent clear, which
     * then removes it, or entirely after. Whether a chunk still belongs to the
     * current stream is the caller's knowledge (PlaybackService's
     * decodeGeneration), which [queueChunk] asks for under the same lock.
     */
    private fun processChunk(serverTimeMicros: Long, pcmData: ByteArray): Unit = stateLock.withLock {
        // Working copies that may be modified by gap/overlap handling
        var workingServerTimeMicros = serverTimeMicros
        var workingPcmData = pcmData

        // Initialize expected next timestamp on first chunk
        val expectedNext = expectedNextTimestampUs
        if (expectedNext == null) {
            expectedNextTimestampUs = serverTimeMicros
        } else {
            // Handle gap: insert silence to fill the gap
            if (serverTimeMicros > expectedNext) {
                val gapUs = serverTimeMicros - expectedNext

                // Only fill gaps larger than threshold (small gaps are normal network jitter)
                if (gapUs > GAP_THRESHOLD_US) {
                    when {
                        // Nothing queued and not playing: start gating places
                        // this chunk by its own timestamp.
                        chunkQueue.isEmpty() && playbackState != PlaybackState.PLAYING -> Unit
                        // The output is already past where the gap starts, so
                        // silence for it would be late from its first frame.
                        // Start gating places this chunk instead.
                        playbackState == PlaybackState.PLAYING && timeFilter.isReady &&
                            timeFilter.serverToClient(expectedNext) <= nowNs() / 1000 ->
                            setPlaybackState(PlaybackState.INITIALIZING)
                        else -> fillGap(expectedNext, gapUs, (pcmData.size / bytesPerFrame).toLong())
                    }
                }
            }
            // Handle overlap: trim the start of the chunk
            else if (serverTimeMicros < expectedNext) {
                val overlapUs = expectedNext - serverTimeMicros
                val overlapFrames = ((overlapUs * sampleRate) / 1_000_000).toInt()
                val trimBytes = overlapFrames * bytesPerFrame

                if (trimBytes < workingPcmData.size) {
                    // Trim the overlapping portion from the start
                    workingPcmData = workingPcmData.copyOfRange(trimBytes, workingPcmData.size)
                    workingServerTimeMicros = expectedNext

                    // Update statistics
                    overlapsTrimmed++
                    val overlapMs = overlapUs / 1000
                    overlapTrimmedMs += overlapMs
                } else {
                    // Entire chunk is overlap - skip it entirely
                    overlapsTrimmed++
                    overlapTrimmedMs += overlapUs / 1000
                    return
                }
            }
        }

        // Check for large discontinuity (new stream or seek) - for logging only
        if (lastChunkServerTime > 0) {
            val serverGap = serverTimeMicros - lastChunkServerTime
            val expectedGapUs = (pcmData.size.toLong() / bytesPerFrame) * microsPerSample.toLong()

            // If gap is more than threshold different from expected, log it
            if (abs(serverGap - expectedGapUs) > DISCONTINUITY_THRESHOLD_US) {
                PlayerLog.Audio.w("Discontinuity detected: gap=${serverGap}us, expected=${expectedGapUs}us")
            }
        }
        lastChunkServerTime = serverTimeMicros

        // Calculate sample count for the (possibly trimmed) chunk
        val sampleCount = workingPcmData.size / bytesPerFrame

        // Skip empty chunks (can happen after trimming)
        if (sampleCount == 0 || workingPcmData.isEmpty()) {
            return
        }

        val clientPlayTime = timeFilter.serverToClient(workingServerTimeMicros)

        val chunk = AudioChunk(
            serverTimeMicros = workingServerTimeMicros,
            pcmData = workingPcmData,
            sampleCount = sampleCount
        )
        evictIfOverCapacity(sampleCount.toLong())
        chunkQueue.add(chunk)
        totalQueuedSamples.addAndGet(sampleCount.toLong())

        // Update expected next timestamp based on this chunk's duration
        val chunkDurationUs = (sampleCount * 1_000_000L) / sampleRate
        expectedNextTimestampUs = workingServerTimeMicros + chunkDurationUs

        // ====================================================================
        // State Machine Transitions in queueChunk()
        // ====================================================================
        // This is where incoming audio chunks trigger state transitions.
        // The key transition here is:
        //   INITIALIZING -> WAITING_FOR_START (first chunk establishes timing)
        //
        // See PlaybackState enum for the complete state diagram.
        // ====================================================================
        when (playbackState) {
            PlaybackState.INITIALIZING -> {
                // TRANSITION: INITIALIZING -> WAITING_FOR_START
                // Trigger: First audio chunk received
                // Action: Record the first chunk's server timestamp as anchor point,
                //         compute scheduled client-time start, begin buffer filling
                firstServerTimestampUs = workingServerTimeMicros
                scheduledStartLoopTimeUs = clientPlayTime
                setPlaybackState(PlaybackState.WAITING_FOR_START)
                PlayerLog.Audio.i("First chunk received: serverTime=${workingServerTimeMicros/1000}ms, " +
                        "scheduled start at ${clientPlayTime/1000}ms, transitioning to WAITING_FOR_START")
            }
            PlaybackState.WAITING_FOR_START, PlaybackState.REANCHORING -> {
                // NO TRANSITION - start gating still has to place the queue head.
                // Action: Update scheduled start time as time sync improves.
                // The time filter's offset estimate improves with more samples,
                // so we recompute the client play time using the original server timestamp.
                // This ensures the scheduled start aligns with the corrected time sync.
                val firstTs = firstServerTimestampUs
                if (firstTs != null) {
                    scheduledStartLoopTimeUs = timeFilter.serverToClient(firstTs)
                }
                // Actual transition to PLAYING happens in playback loop's
                // handleStartGating() once the queue head is due.
            }
            PlaybackState.PLAYING -> {
                // NO TRANSITION - Normal chunk processing: chunks added to
                // queue for playback.
            }
        }
    }

    /**
     * Queue silence for the gap of [gapUs] that starts at [gapStartUs], in
     * pieces of at most [GAP_FILL_PIECE_US] and no more than
     * [MAX_GAP_FILL_US] in all. Under a queue cap the silence takes only the
     * room left beside the [incomingFrames] of the chunk after the gap: it
     * never evicts queued audio, which is the audio due next. What is left
     * of the gap shows up as an early sync error and is realigned from there.
     *
     * Called from [processChunk], with [stateLock] held.
     */
    private fun fillGap(gapStartUs: Long, gapUs: Long, incomingFrames: Long) {
        var totalFrames = (minOf(gapUs, MAX_GAP_FILL_US) * sampleRate) / 1_000_000
        if (maxQueueSamples > 0) {
            totalFrames = minOf(totalFrames, maxQueueSamples - totalQueuedSamples.get() - incomingFrames)
                .coerceAtLeast(0)
        }
        if (totalFrames == 0L) return
        val pieceFrames = (GAP_FILL_PIECE_US * sampleRate) / 1_000_000
        var filledFrames = 0L
        while (filledFrames < totalFrames) {
            val frames = minOf(pieceFrames, totalFrames - filledFrames).toInt()
            chunkQueue.add(AudioChunk(
                serverTimeMicros = gapStartUs + (filledFrames * 1_000_000L) / sampleRate,
                pcmData = ByteArray(frames * bytesPerFrame),  // Zeros = silence
                sampleCount = frames
            ))
            totalQueuedSamples.addAndGet(frames.toLong())
            filledFrames += frames
        }

        gapsFilled++
        gapSilenceMs += (filledFrames * 1000L) / sampleRate
        // Update expected next timestamp to account for inserted silence
        expectedNextTimestampUs = gapStartUs + (filledFrames * 1_000_000L) / sampleRate
    }

    // ========================================================================
    // Start Gating and Reanchoring (from Python reference)
    // ========================================================================

    /**
     * Reset sync baselines for a fresh playback start.
     *
     * Called when transitioning to PLAYING from handleStartGating() to set up
     * clean timing anchors.
     *
     * @param nowMicros Current system time in microseconds (System.nanoTime() / 1000)
     */
    private fun resetSyncBaselines(nowMicros: Long) {
        playbackStartTimeUs = nowMicros
        startTimeCalibrated = false
        samplesReadSinceStart = 0L
        syncErrorUs = 0L
        syncErrorFilter.reset()
        startSnapPending = true
        largeErrorReadings = 0
        largeErrorTimestampNs = Long.MIN_VALUE
    }

    /**
     * Handle start gating - decide when and where to begin playback.
     *
     * Waits for the clock to be synchronised and for a usable DAC position,
     * then lets [handleStartGatingDacAware] align the queue head to the write
     * cursor in one shot.
     *
     * @return true if we should continue waiting, false if ready to play
     */
    private fun handleStartGating(): Boolean = stateLock.withLock {
        // A clear landed during this iteration: reset before starting anything
        if (resetRequested) return true
        // Chunks can arrive before the clock is synchronised; they wait here
        if (!timeFilter.isReady) return true

        val track = audioSink ?: return true
        return handleStartGatingDacAware(track)
    }

    /**
     * DAC-position-aware start gating.
     *
     * Uses AudioTrack.getTimestamp() to determine when a frame written now
     * will reach the DAC, and starts the queue head exactly there (spec:
     * "Large errors and startup"): it waits while the head chunk is not due
     * yet, pads the last few milliseconds with silence, and drops the leading
     * audio that is already late. The playback loop keeps the track fed with
     * silence meanwhile, so its timestamps stay live.
     *
     * While there is no usable timestamp it keeps waiting, however late the
     * head chunk gets: the late audio is dropped once there is one. Only an
     * output that has given none for [TIMESTAMP_WAIT_MAX_US] is started
     * anyway, from [dacTimeWithoutTimestampUs].
     *
     * @return true if we should continue waiting, false if ready to play
     */
    private fun handleStartGatingDacAware(track: AudioSink): Boolean {
        val nowMicros = nowNs() / 1000
        val headChunk = chunkQueue.peek() ?: return true  // No chunks yet, keep waiting

        // What server time will a frame written now reach the DAC at?
        val measuredDacTimeUs = if (dacTimestampsStable) dacTimeOfNextWriteUs(track) else null
        val dacTimeUs = measuredDacTimeUs
            ?: dacTimeWithoutTimestampUs(track, nowMicros)
            ?: return true  // No usable timestamp yet, keep waiting
        val writeCursorServerUs = timeFilter.clientToServer(dacTimeUs)

        // How far is the queue head from the write cursor?
        // Positive = head chunk is not due yet, Negative = head chunk is late (stale)
        val startErrUs = headChunk.serverTimeMicros - writeCursorServerUs

        if (startErrUs > START_PAD_MAX_US) {
            // Queue head is not due yet -- wait while the playback loop feeds
            // the track silence.
            //
            // This branch runs every playback-loop iteration (~10ms) while we wait.
            // Rate-limit the log: first-time entry, then once per second progress,
            // then an exit log on transition to PLAYING. See alignmentWait* fields.
            if (alignmentWaitStartedAtUs == 0L) {
                alignmentWaitStartedAtUs = nowMicros
                alignmentWaitLastLoggedUs = nowMicros
                PlayerLog.Sync.d("DAC-aware start: waiting for alignment, startErr=${startErrUs/1000}ms > ${START_PAD_MAX_US/1000}ms")
            } else if (nowMicros - alignmentWaitLastLoggedUs > 1_000_000L) {
                alignmentWaitLastLoggedUs = nowMicros
                val elapsedMs = (nowMicros - alignmentWaitStartedAtUs) / 1000
                PlayerLog.Sync.d("DAC-aware start: still waiting, startErr=${startErrUs/1000}ms, elapsed=${elapsedMs}ms")
            }
            return true
        }

        if (startErrUs < 0) {
            // Head chunk is late -- drop the chunks that are late in full
            var droppedFrames = 0
            var droppedChunks = 0

            while (true) {
                val chunk = chunkQueue.peek() ?: break
                val chunkEndUs = chunk.serverTimeMicros + (chunk.sampleCount * 1_000_000L) / sampleRate
                if (chunkEndUs > writeCursorServerUs) break  // Part of this chunk is still due

                chunkQueue.poll()
                totalQueuedSamples.addAndGet(-chunk.sampleCount.toLong())
                droppedFrames += chunk.sampleCount
                droppedChunks++
                chunksDropped++
            }

            framesDropped += droppedFrames.toLong()
            PlayerLog.Sync.d("DAC-aware start: dropped $droppedChunks stale chunks ($droppedFrames frames)")
        }

        // Update timing anchor to actual queue head
        val alignedHead = chunkQueue.peek()
        if (alignedHead == null) {
            // Dropped everything -- wait for more chunks
            PlayerLog.Sync.w("DAC-aware start: all chunks were stale, waiting for more")
            return true
        }

        // One-shot alignment of the head chunk to the write cursor: silence up
        // to its start time if early, or drop its late leading frames.
        val finalErr = alignedHead.serverTimeMicros - writeCursorServerUs
        // The late audio dropped can sit in front of a gap in the timeline:
        // a head that is still not due waits like any other, so the silence
        // padded here, with the lock held, stays within START_PAD_MAX_US.
        if (finalErr > START_PAD_MAX_US) return true
        val alignFrames = (abs(finalErr) * sampleRate) / 1_000_000
        if (finalErr >= 0) {
            snapDropFrames = 0
            writeSilence(track, alignFrames)
        } else {
            snapDropFrames = alignFrames
        }
        postDryCushion = false

        firstServerTimestampUs = alignedHead.serverTimeMicros
        scheduledStartLoopTimeUs = timeFilter.serverToClient(alignedHead.serverTimeMicros)

        resetSyncBaselines(nowMicros)

        if (measuredDacTimeUs == null) {
            PlayerLog.Sync.w("No usable DAC timestamp for ${(nowMicros - lastUsableTimestampAtUs) / 1000}ms: " +
                "starting from the playback head position, unsynchronised until one appears")
        }

        // Diagnostic logging
        val bufferedMs = (totalQueuedSamples.get() * 1000) / sampleRate
        PlayerLog.Sync.i("DAC-aware start gating transition: " +
            "startErr=${startErrUs/1000}ms, finalErr=${finalErr}us, " +
            "firstServerTs=${firstServerTimestampUs}us, " +
            "kalmanOffset=${timeFilter.offsetMicros/1000}ms, " +
            "kalmanMeasurements=${timeFilter.measurementCountValue}, " +
            "bufferedChunks=${chunkQueue.size}, bufferedMs=$bufferedMs")

        // Exit log for the rate-limited alignment-wait path: emit total elapsed
        // so ops can see how long the DAC took to catch up. Reset both fields
        // so the next alignment cycle (e.g. after a track change) starts fresh.
        if (alignmentWaitStartedAtUs != 0L) {
            val waitElapsedMs = (nowMicros - alignmentWaitStartedAtUs) / 1000
            PlayerLog.Sync.i("DAC-aware start: alignment complete after ${waitElapsedMs}ms wait")
            alignmentWaitStartedAtUs = 0L
            alignmentWaitLastLoggedUs = 0L
        }

        setPlaybackState(PlaybackState.PLAYING)
        PlayerLog.Sync.i("DAC-aware start gating complete: now PLAYING")
        return false
    }

    /**
     * Stand-in for [dacTimeOfNextWriteUs] on an output that yields no usable
     * AudioTimestamp: null until there has been none for
     * [TIMESTAMP_WAIT_MAX_US], then an estimate from the playback head
     * position. That counts the audio already written to the track, so the
     * start is not late by its depth, but not the latency below the mixer,
     * and nothing measures or corrects the result until timestamps appear.
     */
    private fun dacTimeWithoutTimestampUs(track: AudioSink, nowMicros: Long): Long? {
        if (nowMicros - lastUsableTimestampAtUs <= TIMESTAMP_WAIT_MAX_US) return null
        val pendingFrames = framesAhead(totalFramesWritten.get(), track.playbackHeadPosition.toLong())
            .coerceAtLeast(0)
        return nowMicros + (pendingFrames * 1_000_000L) / sampleRate
    }

    /**
     * Frames written that are still ahead of [position], a frame position
     * read from the track. AudioTrack positions keep only their low 32 bits
     * and wrap (about every 25 hours at 48 kHz), while [totalFramesWritten]
     * does not, so the difference is taken in 32 bits. What is really
     * pending is always far below 2^31 frames.
     */
    private fun framesAhead(written: Long, position: Long): Long = (written - position).toInt().toLong()

    /**
     * How long the audio already written keeps the track itself fed: written
     * frames ahead of the playback head, which is where the mixer reads. The
     * timestamp is no use here: it counts the latency below the mixer as
     * pending, so on a Bluetooth route the track could run dry while it still
     * reported a couple of hundred milliseconds.
     */
    private fun writtenAheadUs(track: AudioSink): Long {
        val pendingFrames = framesAhead(totalFramesWritten.get(), track.playbackHeadPosition.toLong())
            .coerceAtLeast(0)
        return (pendingFrames * 1_000_000L) / sampleRate
    }

    /**
     * Keep the track fed with silence while nothing is playing, and note when
     * its timestamps have become usable for start gating.
     *
     * A track left to underrun stalls with its timestamps frozen, so silence
     * is written whenever the pending-to-DAC depth is below a threshold. The
     * silence goes through [writeSilence] like everything else written, so
     * the frame count stays in step with the track's frame position.
     */
    private fun writeSilenceKeepAlive() {
        val track = audioSink ?: return

        if (postDryCushion) {
            // A small cushion ahead of the playback head: the head is always
            // there, timestamp or not, so the depth is always known.
            val aheadUs = writtenAheadUs(track)
            if (aheadUs <= TRACK_CUSHION_US) {
                writeSilence(track, ((TRACK_CUSHION_US - aheadUs) * sampleRate) / 1_000_000 + silenceFrameCount)
            }
        } else {
            val pendingUs = getPendingToDacUs(track)
            val aheadUs = writtenAheadUs(track)
            if (pendingUs <= SILENCE_KEEPALIVE_THRESHOLD_US || aheadUs <= TRACK_CUSHION_US) {
                // Top the buffer back up to the threshold plus one 10ms block. A fixed
                // 10ms per loop iteration is slightly less than real time, so the track
                // would drain and sit in permanent underrun. Without a timestamp
                // (pendingUs == 0) the depth is unknown, so only the floor below
                // applies. The threshold is measured by the timestamp, which counts
                // the latency below the mixer: where that is more than the
                // threshold the track itself would starve, so it never holds less
                // than the cushion ahead of its playback head.
                val deficitUs = maxOf(
                    if (pendingUs > 0) SILENCE_KEEPALIVE_THRESHOLD_US - pendingUs else 0L,
                    TRACK_CUSHION_US - aheadUs,
                ).coerceAtLeast(0L)
                writeSilence(track, (deficitUs * sampleRate) / 1_000_000 + silenceFrameCount)
            }
        }

        // Start gating waits for consecutive usable reads (DAC has started,
        // track is running). A timestamp counts once: one that has not moved
        // on since the last read is a stalled track's, frozen where it stopped.
        if (dacTimeOfNextWriteUs(track) != null) {
            lastUsableTimestampAtUs = nowNs() / 1000
            if (lastDacTimestampNs != lastCountedTimestampNs) {
                lastCountedTimestampNs = lastDacTimestampNs
                consecutiveValidTimestamps++
            }
            if (consecutiveValidTimestamps >= TIMESTAMP_STABLE_READS && !dacTimestampsStable) {
                dacTimestampsStable = true
                PlayerLog.Sync.i("DAC timestamps stable after $consecutiveValidTimestamps consecutive reads")
            }
        } else {
            consecutiveValidTimestamps = 0
        }
    }

    /**
     * Trigger a reanchor: an error too large to correct in place, such as a
     * step in output_delay_ms or the sync offset, or in the time filter.
     *
     * The queue is kept and goes back through start gating ([realignQueue]),
     * so the cost is the step itself. Late: the track is flushed, its audio
     * being late too, and start gating drops the late part of the queue.
     * Early: what the track holds plays out and silence follows until the
     * queue head is due, as the spec's one-shot resync inserts silence.
     *
     * A cooldown holds it back only while the previous reanchor has not
     * brought the error back in range, so a realignment that does not work
     * cannot repeat in a tight loop.
     *
     * @return true if reanchor was triggered, false if still in cooldown
     */
    private fun triggerReanchor(): Boolean {
        val nowMicros = nowNs() / 1000
        val timeSinceLastReanchor = nowMicros - lastReanchorTimeUs

        if (!reanchorSettled && timeSinceLastReanchor < REANCHOR_COOLDOWN_US) {
            return false
        }

        PlayerLog.Sync.w("Large sync error: ${syncErrorUs / 1000}ms - realigning the queue through start gating")

        lastReanchorTimeUs = nowMicros
        reanchorSettled = false
        stateLock.withLock {
            if (syncErrorUs > 0) resetRequested = true
            realignQueue()
        }
        syncCorrections++
        reanchorCount++

        return true
    }

    /**
     * Main playback loop that writes audio to AudioTrack at the correct time.
     *
     * Uses a state machine for start gating and sample insert/drop for sync correction.
     * This is imperceptible to the listener (no pitch/tempo changes).
     */
    private fun startPlaybackLoop() {
        val currentScope = scope ?: run {
            PlayerLog.Audio.e("Cannot start playback loop - scope is null")
            return
        }

        playbackJob = currentScope.launch {
            // Confirms per-device whether THREAD_PRIORITY_URGENT_AUDIO was
            // actually honored. Some OEMs clamp audio priorities for non-system
            // apps; logging the effective tid/priority makes field triage
            // deterministic. On a healthy device we expect priority = -19.
            val tid = Process.myTid()
            PlayerLog.Audio.i(
                "Playback loop thread: name=${Thread.currentThread().name} " +
                    "tid=$tid priority=${Process.getThreadPriority(tid)}"
            )
            PlayerLog.Audio.d("Playback loop started, initial state=$playbackState")

            while (isActive && isPlaying.get()) {
                val waitMs = playbackLoopStep()
                if (waitMs > 0) delay(waitMs)
            }

            PlayerLog.Audio.d("Playback loop ended")
        }
    }

    /**
     * One iteration of the playback loop. Audio thread only.
     *
     * @return milliseconds to wait before the next iteration, 0 for none
     */
    private fun playbackLoopStep(): Long {
        if (isPaused.get()) return STATE_POLL_DELAY_MS

        if (resetRequested) {
            // Taken under the lock, so only once the clear that raised it
            // has finished.
            stateLock.withLock { resetRequested = false }
            resetPlayback()
        }

        // Left PLAYING without a reset: the output ran dry, a gap was already
        // passed, or an early realignment. No one-shot drop meant for the
        // audio before carries over, and only a small cushion of silence is
        // kept meanwhile (postDryCushion). A track with frames still ahead of
        // its playback head, and giving fresh timestamps, is running: the
        // cushion lands before the mixer next reads, and start gating can use
        // the timestamps at once. Once the mixer has taken everything it may
        // already have mixed a cycle without the track, a gap the last
        // timestamp knows nothing of, and one under the age limit can be a
        // stalled track's, frozen. So its checks start over, from fresh
        // reads. The wait for a timestamp restarts only on an output that has
        // been giving them: one that never has keeps starting from the
        // playback head.
        val state = playbackState
        if (loopWasPlaying && state != PlaybackState.PLAYING) {
            val track = audioSink
            if (track == null || writtenAheadUs(track) == 0L || dacTimeOfNextWriteUs(track) == null) {
                consecutiveValidTimestamps = 0
                dacTimestampsStable = false
                val nowUs = nowNs() / 1000
                if (nowUs - lastUsableTimestampAtUs <= TIMESTAMP_WAIT_MAX_US) lastUsableTimestampAtUs = nowUs
            }
            snapDropFrames = 0
            postDryCushion = true
        }
        loopWasPlaying = state == PlaybackState.PLAYING

        // State machine for synchronized playback
        when (state) {
            PlaybackState.INITIALIZING -> {
                // Write silence to keep DAC timestamps warm while waiting
                // for first chunk.
                writeSilenceKeepAlive()
                return STATE_POLL_DELAY_MS
            }

            PlaybackState.WAITING_FOR_START, PlaybackState.REANCHORING -> {
                // Start once the queue head is due, however much is queued: a
                // head that is due and not started is only dropped as late.
                if (handleStartGating()) {
                    // Still waiting for the scheduled start.
                    // Keep the track fed with silence throughout: a track
                    // left to underrun stalls with its timestamps frozen,
                    // and a start aligned against those is off by however
                    // long it sat idle.
                    writeSilenceKeepAlive()
                    return STATE_POLL_DELAY_MS
                }
                // handleStartGating() transitioned us to PLAYING
            }

            PlaybackState.PLAYING -> {
                // Normal playback - handled below
            }
        }

        // PLAYING state: process chunks with sync correction
        if (chunkQueue.isEmpty()) {
            // Emptied by a clear, not run dry: the reset comes next
            if (resetRequested) return 0
            // Nothing decoded to write, but the track is still playing what
            // it holds: not an underrun, and the sync estimate stands. On a
            // high-latency route the track itself holds little (pacing counts
            // the latency below the mixer), so only nearly empty is dry.
            val track = audioSink ?: return BUFFER_EMPTY_DELAY_MS
            if (writtenAheadUs(track) >= DRY_AHEAD_US) return BUFFER_EMPTY_DELAY_MS
            // The output is running dry. What arrives next goes through start
            // gating ("recovery from underrun"): late audio is dropped and
            // early audio waits, while the keepalive keeps the track running.
            stateLock.withLock {
                if (!resetRequested && chunkQueue.isEmpty() && playbackState == PlaybackState.PLAYING) {
                    bufferUnderrunCount++
                    setPlaybackState(PlaybackState.INITIALIZING)
                }
            }
            return 0
        }

        // Pending-to-DAC pacing: only mechanism needed for write timing.
        // The Python CLI uses a pull/callback model (audio system requests
        // frames); on Android we push, so we pace writes by keeping the
        // AudioTrack ring buffer at a target depth. This replaces the old
        // effectiveLead scheduling which drifted due to Kalman offset changes
        // between chunk-queue time and chunk-play time.
        //
        // The depth is read straight from the track; it is 0 while there is
        // no timestamp. Pacing must not wait on dacTimestampsStable: that is
        // only set before a start, so it is false for the rest of the stream
        // after a resume, and the track would fill its whole buffer.
        val pendingToDacUs = audioSink?.let { getPendingToDacUs(it) } ?: 0L

        // Rate-limited DAC pacing diagnostics. The watchdog shares this
        // cadence so stuck-state warnings come out on the same log tick.
        val nowMicros = nowNs() / 1000
        checkStuckState()
        if (nowMicros - lastDacPacingLogTimeUs > DAC_PACING_LOG_INTERVAL_US) {
            lastDacPacingLogTimeUs = nowMicros
            PlayerLog.Sync.d("DAC pacing: pending=${pendingToDacUs/1000}ms, syncErr=${syncErrorUs}us, " +
                "smoothed=${syncErrorFilter.offsetMicros}us, dropped=$framesDropped, inserted=$framesInserted")
        }

        // Pause writing when the AudioTrack buffer is sufficiently full. The
        // depth counts the latency below the mixer: where that is more than
        // the target, the track itself would starve, so it is kept fed to
        // the cushion ahead of its playback head regardless.
        if (pendingToDacUs > TARGET_PENDING_US + PENDING_TOL_US &&
            audioSink.let { it == null || writtenAheadUs(it) > TRACK_CUSHION_US }
        ) {
            return STATE_POLL_DELAY_MS
        }

        // Reanchor once consecutive readings agree the error is too large to
        // correct in place
        if (largeErrorReadings >= REANCHOR_CONFIRM_READINGS && triggerReanchor()) {
            return 0
        }

        // Take the head in one step. Nothing is taken once a clear has asked
        // for a reset, or once another thread has sent playback back to start
        // gating since this iteration read the state: that audio waits for it.
        val chunk = stateLock.withLock {
            if (resetRequested || playbackState != PlaybackState.PLAYING) null
            else chunkQueue.poll()?.also { totalQueuedSamples.addAndGet(-it.sampleCount.toLong()) }
        } ?: return 0

        // Normal playback: update correction schedule and write chunk
        playChunkWithCorrection(chunk)
        return 0
    }

    /**
     * Watchdog invoked once per stats-log cycle. Warns if the state machine
     * has been in a non-PLAYING state for more than STUCK_STATE_WARNING_US
     * while chunks are arriving (indicating the pipeline is wedged, not
     * just idle).
     *
     * Diagnostic only -- no recovery action.
     */
    private fun checkStuckState() {
        val nowUs = nowNs() / 1000
        val state = playbackState

        if (state != lastObservedState) {
            lastObservedState = state
            stuckStateEnteredAtUs = nowUs
            return
        }

        if (state == PlaybackState.PLAYING) return

        val stuckUs = nowUs - stuckStateEnteredAtUs
        if (stuckUs < STUCK_STATE_WARNING_US) return

        // Don't spam when there's no audio backlog -- that's a genuinely
        // idle state (e.g. user paused), not a deadlock.
        if (totalQueuedSamples.get() == 0L) return

        // Rate-limit: once warned, stay quiet for STUCK_STATE_WARNING_INTERVAL_US.
        // The `lastStuckWarningAtUs != 0L` guard ensures the first warning always
        // fires -- otherwise `nowUs - 0` is trivially small and the watchdog
        // would silently suppress its very first report.
        if (lastStuckWarningAtUs != 0L &&
            nowUs - lastStuckWarningAtUs < STUCK_STATE_WARNING_INTERVAL_US
        ) return
        lastStuckWarningAtUs = nowUs

        val bufferedMs = (totalQueuedSamples.get() * 1000) / sampleRate
        PlayerLog.Audio.w(
            "WATCHDOG: state=$state stuck for ${stuckUs / 1000}ms, " +
                "buffered=${bufferedMs}ms, chunks=${chunkQueue.size}, " +
                "dacTimestampsStable=$dacTimestampsStable"
        )
    }

    /**
     * Decide whether the next correction step drops or duplicates frames, and
     * how soon the one after it may follow.
     *
     * Follows the spec's suggested strategy (roles/player/v1.md, "Sample
     * deletion and insertion"): outside a ~100us dead band, remove or repeat
     * [correctionFrames] frames (21us of audio) so the error shrinks. One step
     * per [correctionIntervalFrames] (20ms) changes the speed by about 0.1%
     * and absorbs 1ms of drift per second.
     *
     * "Raise N up to this limit when a larger error needs it to come back
     * within +/-1 ms in 10 seconds": past the floor the steps come closer
     * together instead, which reaches the limit in smaller steps. The spacing
     * is kept until the error is back inside the floor; widened again as the
     * error shrinks, it would take far longer than that.
     *
     * Sign convention: positive error = audio reaches the DAC late -> DROP,
     * negative error = early -> INSERT.
     */
    private fun updateCorrectionSchedule() {
        val errorUs = syncErrorFilter.offsetMicros
        val allowed = correctionsAllowed(nowNs() / 1000)
        correctionEveryFrames = if (allowed && abs(errorUs) > ACCURACY_FLOOR_US) {
            val neededFrames = correctionFrames * RECOVERY_US / abs(errorUs)
            minOf(correctionEveryFrames.toLong(), neededFrames).toInt().coerceAtLeast(minCorrectionIntervalFrames)
        } else {
            correctionIntervalFrames
        }
        dropEveryNFrames = if (allowed && errorUs > DEADBAND_THRESHOLD_US) correctionEveryFrames else 0
        insertEveryNFrames = if (allowed && errorUs < -DEADBAND_THRESHOLD_US) correctionEveryFrames else 0
    }

    /**
     * Corrections (soft or one-shot) are held back until a sync error has been
     * measured, and while timing is still settling after a start or an
     * underrun.
     */
    private fun correctionsAllowed(nowUs: Long): Boolean {
        if (!startTimeCalibrated) return false
        if (playingStateEnteredAtUs > 0 && nowUs - playingStateEnteredAtUs < STARTUP_GRACE_PERIOD_US) return false
        return true
    }

    /**
     * Write a chunk to AudioTrack, applying any pending one-shot resync and
     * the soft drop/duplicate correction.
     */
    private fun playChunkWithCorrection(chunk: AudioChunk) {
        val track = audioSink ?: return

        // Track samples consumed for sync error calculation
        samplesReadSinceStart += chunk.sampleCount

        // Measure before writing; skipped while a one-shot drop is still being
        // applied, because the error it corrects is not gone yet.
        if (snapDropFrames == 0L) {
            updateSyncError(track, chunk)
        }

        // One-shot resync, late case: drop the leading frames we are behind by.
        val skipFrames = minOf(snapDropFrames, chunk.sampleCount.toLong()).toInt()
        snapDropFrames -= skipFrames
        framesDropped += skipFrames

        val written = writeWithCorrection(track, chunk.pcmData, skipFrames * bytesPerFrame)

        // Update frame tracking
        val framesWritten = written / bytesPerFrame
        totalFramesWritten.addAndGet(framesWritten.toLong())

        // Update server timeline cursor - tracks input frames CONSUMED (read side).
        // Initialize from chunk's server timestamp on first chunk, then advance
        // by input frames consumed. This matches Python CLI's _server_ts_cursor_us.
        if (serverTimelineCursor == 0L) {
            serverTimelineCursor = chunk.serverTimeMicros
        }
        // Input frames consumed = chunk sample count (all input frames are read).
        // Drops consume extra input without outputting (already counted in sampleCount).
        // Inserts output extra without consuming input (don't affect sampleCount).
        advanceServerCursorFrames(chunk.sampleCount)

        chunksPlayed++
    }

    /**
     * Write PCM from [startOffset], dropping or duplicating [correctionFrames]
     * frames at most once per [correctionEveryFrames].
     *
     * Drop leaves out the last frames of a slice so its neighbours abut;
     * duplicate repeats the last frame of the slice. Everything else is
     * written bit-exact.
     *
     * @return Total bytes written to AudioTrack
     */
    private fun writeWithCorrection(track: AudioSink, pcmData: ByteArray, startOffset: Int): Int {
        var offset = startOffset
        var totalWritten = 0

        while (pcmData.size - offset >= bytesPerFrame) {
            val frames = minOf(
                (pcmData.size - offset) / bytesPerFrame,
                correctionEveryFrames - framesSinceCorrection
            )
            framesSinceCorrection += frames
            var size = frames * bytesPerFrame
            var duplicates = 0

            if (framesSinceCorrection >= correctionEveryFrames) {
                framesSinceCorrection = 0
                updateCorrectionSchedule()
                // The filter is told about each step so it keeps estimating the
                // remaining error instead of lagging behind our own corrections.
                if (dropEveryNFrames > 0 && frames > correctionFrames) {
                    size -= correctionFrames * bytesPerFrame
                    framesDropped += correctionFrames
                    syncErrorFilter.shift(-correctionFrames * microsPerSample)
                } else if (insertEveryNFrames > 0) {
                    duplicates = correctionFrames
                    framesInserted += correctionFrames
                    syncErrorFilter.shift(correctionFrames * microsPerSample)
                } else if (dropEveryNFrames > 0) {
                    // Due too early in the chunk to drop anything: try again
                    // a few frames on. A whole interval on, with chunks of
                    // that length, it would be here again every time.
                    framesSinceCorrection = correctionEveryFrames - correctionFrames - 1
                }
            }

            var written = track.write(pcmData, offset, size)
            repeat(duplicates) {
                if (written >= 0) {
                    val dup = track.write(pcmData, offset + size - bytesPerFrame, bytesPerFrame)
                    written = if (dup < 0) dup else written + dup
                }
            }
            if (written < 0) {
                PlayerLog.Audio.e("AudioTrack write error: $written")
                break
            }
            totalWritten += written
            offset += frames * bytesPerFrame
        }

        return totalWritten
    }

    /**
     * Write [frames] frames of silence, keeping the frame accounting in step.
     * Stops early when a reset has been asked for: the track is flushed next.
     */
    private fun writeSilence(track: AudioSink, frames: Long) {
        var remaining = frames * bytesPerFrame
        while (remaining > 0 && !resetRequested) {
            val written = track.write(silenceBuffer, 0, minOf(remaining, silenceBuffer.size.toLong()).toInt())
            if (written <= 0) return
            totalFramesWritten.addAndGet((written / bytesPerFrame).toLong())
            remaining -= written
        }
    }

    // ========================================================================
    // Sync Error Calculation
    // ========================================================================

    /**
     * Measure the sync error of [chunk], which is about to be written, and
     * resync in one shot if it is beyond what soft correction should handle.
     *
     * The error is where the write cursor will reach the DAC, converted to
     * server time by the time filter, minus the chunk's own server timestamp.
     * Each chunk is measured against its own timestamp, so nothing is carried
     * over from the start of the stream that could hide a constant offset.
     *
     * Sign convention:
     *   Positive = chunk reaches the DAC late  -> need DROP
     *   Negative = chunk reaches the DAC early -> need INSERT
     *
     * One-shot resync (spec: "Large errors and startup"): once the smoothed
     * error is past [SNAP_THRESHOLD_US], more than soft correction can bring
     * back in 10 seconds, drop a leading prefix equal to the error if late, or
     * write silence of the same duration if early. This reading must agree
     * with the estimate from the readings before it, so a single bad timestamp
     * cannot trigger it.
     *
     * What a start was off by is resynced too, from +/-1 ms ("on a new
     * connection, stream/start [...] or recovery from underrun, snap to the
     * correct position in one shot instead of soft-correcting"): start gating
     * placed it from one reading, or from none. It is judged once, by the
     * readings of the grace period together, so that timestamps that jitter
     * cannot keep resyncing it.
     *
     * An error past [REANCHOR_THRESHOLD_US] is only counted here; the loop
     * realigns the queue through start gating once readings confirm it.
     */
    private fun updateSyncError(track: AudioSink, chunk: AudioChunk) {
        if (playbackState != PlaybackState.PLAYING) return
        // A reset filter (e.g. on a network change) maps nothing yet
        if (!timeFilter.isReady) return
        val dacTimeUs = dacTimeOfNextWriteUs(track) ?: return
        val nowUs = nowNs() / 1000
        lastUsableTimestampAtUs = nowUs

        val errorUs = timeFilter.clientToServer(dacTimeUs) - chunk.serverTimeMicros
        syncErrorUs = errorUs
        if (!startTimeCalibrated) {
            startTimeCalibrated = true
            // The grace period is for readings to settle: it starts with them
            if (playingStateEnteredAtUs > 0) playingStateEnteredAtUs = nowUs
        }
        if (abs(errorUs) > REANCHOR_THRESHOLD_US) {
            // Chunks written back to back can be measured against the same
            // timestamp; a reading confirms another only from a newer one.
            if (lastDacTimestampNs != largeErrorTimestampNs) {
                largeErrorTimestampNs = lastDacTimestampNs
                largeErrorReadings++
            }
            return
        }
        largeErrorReadings = 0
        largeErrorTimestampNs = Long.MIN_VALUE
        reanchorSettled = true
        val smoothedUs = syncErrorFilter.offsetMicros
        syncErrorFilter.update(errorUs, nowUs)

        if (!correctionsAllowed(nowUs)) return
        val judgingStart = startSnapPending
        startSnapPending = false
        val thresholdUs = if (judgingStart) ACCURACY_FLOOR_US else SNAP_THRESHOLD_US
        val late = errorUs > thresholdUs && smoothedUs > thresholdUs
        val early = errorUs < -thresholdUs && smoothedUs < -thresholdUs
        if (!late && !early) return

        val frames = (abs(if (judgingStart) smoothedUs else errorUs) * sampleRate) / 1_000_000
        if (late) {
            snapDropFrames = frames
        } else {
            writeSilence(track, frames)
            framesInserted += frames
        }
        PlayerLog.Sync.w("One-shot resync: error=${errorUs}us, smoothed=${smoothedUs}us, " +
            "${if (late) "dropping" else "inserting"} $frames frames")
        syncCorrections++
        syncErrorFilter.reset()
        playingStateEnteredAtUs = nowUs  // let the filter settle before correcting again
    }

    /**
     * Local time (microseconds on the System.nanoTime clock) at which the next
     * frame written to the track will reach the DAC, or null if there is no
     * usable AudioTimestamp.
     *
     * AudioTimestamp.nanoTime is already on the System.nanoTime clock, so it
     * is used as-is. A timestamp is not usable when the track has stalled
     * after an underrun (position and time are frozen, so extrapolating from
     * them is wrong) or when it still reports a position from before a flush.
     */
    private fun dacTimeOfNextWriteUs(track: AudioSink): Long? {
        val ts = track.getTimestamp() ?: return null
        if (ts.framePosition <= 0) return null
        val tsUs = ts.nanoTime / 1000
        if (nowNs() / 1000 - tsUs > TIMESTAMP_MAX_AGE_US) return null
        val pendingFrames = framesAhead(totalFramesWritten.get(), ts.framePosition)
        if (pendingFrames < 0 || pendingFrames > track.bufferSizeInBytes / bytesPerFrame + sampleRate) return null
        lastDacTimestampNs = ts.nanoTime
        return tsUs + (pendingFrames * 1_000_000L) / sampleRate
    }

    /**
     * Compute microseconds between AudioTrack write cursor and DAC output position.
     * Returns 0 if AudioTimestamp is unavailable or invalid.
     */
    private fun getPendingToDacUs(track: AudioSink): Long {
        val ts = track.getTimestamp() ?: return 0L
        if (ts.framePosition <= 0) return 0L
        val pendingFrames = framesAhead(totalFramesWritten.get(), ts.framePosition).coerceAtLeast(0)
        return (pendingFrames * 1_000_000L) / sampleRate
    }

    /**
     * Advance the server timeline cursor by a number of input frames consumed.
     *
     * Matches Python CLI's _advance_server_cursor_frames: uses integer accumulator
     * to avoid floating-point drift over long playback sessions.
     *
     * @param frames Number of input frames consumed (read from queue)
     */
    private fun advanceServerCursorFrames(frames: Int) {
        if (frames <= 0) return
        serverTimelineCursorRemainder += frames.toLong() * 1_000_000L
        if (serverTimelineCursorRemainder >= sampleRate) {
            val incUs = serverTimelineCursorRemainder / sampleRate
            serverTimelineCursorRemainder %= sampleRate
            serverTimelineCursor += incUs
        }
    }

    /**
     * Get the server timeline cursor (where we've READ/CONSUMED audio up to).
     *
     * @return Server time in microseconds of input audio consumed from the queue
     */
    fun getServerTimelineCursorUs(): Long = serverTimelineCursor

    /**
     * Get the current sync error.
     *
     * Positive = behind (haven't read enough) → need to DROP
     * Negative = ahead (read too much) → need to INSERT
     *
     * @return Sync error in microseconds
     */
    fun getSyncErrorUs(): Long = syncErrorUs

    /**
     * Check if start time has been calibrated from AudioTimestamp.
     */
    fun isStartTimeCalibrated(): Boolean = startTimeCalibrated

    /**
     * Get the sync error filter's drift value.
     */
    fun getSyncErrorDrift(): Double = syncErrorFilter.driftValue

    /**
     * Get the remaining grace period time in microseconds.
     * Returns -1 if grace period is not active.
     */
    fun getGracePeriodRemainingUs(): Long {
        if (playingStateEnteredAtUs <= 0) return -1
        val nowUs = nowNs() / 1000
        val elapsed = nowUs - playingStateEnteredAtUs
        val remaining = STARTUP_GRACE_PERIOD_US - elapsed
        return if (remaining > 0) remaining else -1
    }

    /**
     * Get current playback state.
     */
    fun getPlaybackState(): PlaybackState = playbackState

    /**
     * Get current buffered duration in milliseconds.
     */
    fun getBufferedDurationMs(): Long {
        return (totalQueuedSamples.get() * 1000) / sampleRate
    }

    /**
     * Whether nothing is left to play: the queue is empty and the player is
     * not playing - the output has run dry, or start gating dropped every
     * chunk as late. The track holds nothing but silence, so releasing it
     * now cuts nothing off. While PLAYING, an empty queue still has audio in
     * the track, until the output runs dry.
     */
    fun hasPlayedOut(): Boolean =
        chunkQueue.isEmpty() && playbackState != PlaybackState.PLAYING

    /**
     * Set the callback for playback state changes.
     */
    fun setStateCallback(callback: SyncAudioPlayerCallback?) {
        stateCallback = callback
    }

    /**
     * Update playback state and notify callback if changed.
     * Thread-safe via stateLock (ReentrantLock allows re-entry from callers already holding lock).
     */
    private fun setPlaybackState(newState: PlaybackState) {
        stateLock.withLock {
            if (playbackState != newState) {
                // Track when we enter PLAYING state for grace period calculation
                if (newState == PlaybackState.PLAYING && playbackState != PlaybackState.PLAYING) {
                    playingStateEnteredAtUs = nowNs() / 1000
                    PlayerLog.Audio.d("Entered PLAYING state - grace period starts (${STARTUP_GRACE_PERIOD_US/1000}ms)")
                }
                playbackState = newState
                stateCallback?.onPlaybackStateChanged(newState)
            }
        }
    }

    /**
     * Get current sync statistics.
     */
    fun getStats(): SyncStats {
        return SyncStats(
            chunksReceived = chunksReceived,
            chunksPlayed = chunksPlayed,
            chunksDropped = chunksDropped,
            syncCorrections = syncCorrections,
            queuedSamples = totalQueuedSamples.get(),
            isPlaying = isPlaying.get(),
            // Playback state machine
            playbackState = playbackState,
            scheduledStartLoopTimeUs = scheduledStartLoopTimeUs,
            firstServerTimestampUs = firstServerTimestampUs,
            // Sync error (simplified Windows SDK style)
            syncErrorUs = syncErrorUs,
            smoothedSyncErrorUs = syncErrorFilter.offsetMicros,
            startTimeCalibrated = startTimeCalibrated,
            samplesReadSinceStart = samplesReadSinceStart,
            serverTimelineCursorUs = serverTimelineCursor,
            totalFramesWritten = totalFramesWritten.get(),
            // Sample insert/drop correction stats
            framesInserted = framesInserted,
            framesDropped = framesDropped,
            insertEveryNFrames = insertEveryNFrames,
            dropEveryNFrames = dropEveryNFrames,
            // Gap/overlap handling stats
            gapsFilled = gapsFilled,
            gapSilenceMs = gapSilenceMs,
            overlapsTrimmed = overlapsTrimmed,
            overlapTrimmedMs = overlapTrimmedMs,
            // New stats for comprehensive debugging
            reanchorCount = reanchorCount,
            bufferUnderrunCount = bufferUnderrunCount,
            syncErrorDrift = syncErrorFilter.driftValue,
            gracePeriodRemainingUs = getGracePeriodRemainingUs(),
            dacTimestampsStable = dacTimestampsStable
        )
    }

    data class SyncStats(
        val chunksReceived: Long,
        val chunksPlayed: Long,
        val chunksDropped: Long,
        val syncCorrections: Long,
        val queuedSamples: Long,
        val isPlaying: Boolean,
        // Playback state machine stats
        val playbackState: PlaybackState = PlaybackState.INITIALIZING,
        val scheduledStartLoopTimeUs: Long? = null,
        val firstServerTimestampUs: Long? = null,
        // Sync error stats (simplified Windows SDK style)
        val syncErrorUs: Long = 0,
        val smoothedSyncErrorUs: Long = 0,
        val startTimeCalibrated: Boolean = false,
        val samplesReadSinceStart: Long = 0,
        val serverTimelineCursorUs: Long = 0,
        val totalFramesWritten: Long = 0,
        // Sample insert/drop correction stats
        val framesInserted: Long = 0,
        val framesDropped: Long = 0,
        val insertEveryNFrames: Int = 0,
        val dropEveryNFrames: Int = 0,
        // Gap/overlap handling stats
        val gapsFilled: Long = 0,
        val gapSilenceMs: Long = 0,
        val overlapsTrimmed: Long = 0,
        val overlapTrimmedMs: Long = 0,
        // New stats for comprehensive debugging
        val reanchorCount: Long = 0,
        val bufferUnderrunCount: Long = 0,
        val dacCalibrationCount: Int = 0,
        val syncErrorDrift: Double = 0.0,
        val gracePeriodRemainingUs: Long = -1,
        val dacTimestampsStable: Boolean = false
    )
}
