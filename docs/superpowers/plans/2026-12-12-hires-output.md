# Hi-res Output Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** With "Hi-res audio" on, each track plays at its own sample rate and depth (up to 192 kHz / 24-bit) on the Shield over HDMI.

**Architecture:** `client/hello` advertises FLAC then PCM at every rate the HDMI output reports, and the server picks per track. The decoded queue stays packed 24-bit; conversion to float happens only at the `AudioTrack` boundary below API 31.

**Tech Stack:** Kotlin, KMP `:shared`, Android library `:player`, `:app` (Compose), MediaCodec, AudioTrack, JUnit4 + MockK.

**Spec:** `docs/superpowers/specs/2026-12-12-hires-output-design.md`

## Global Constraints

- With the setting off, behaviour is exactly today's.
- Rates: 44100, 48000, 88200, 96000, 176400, 192000. Depths: 24 and 16, never 32. Stereo only. No Opus with hi-res on.
- No rates reported by the output means 48000 only. Low memory mode wins over hi-res.
- minSdk 26; 24-bit integer PCM needs API 31; the Shield is API 30.
- No emojis; ASCII in code, logs and UI strings.
- No Claude attribution in commits or PR text.
- Work on branch `feature/hires-output`, not `main`.
- Run Gradle from `android/` with:
  `export JAVA_HOME=$HOME/.sdkman/candidates/java/25.0.3-tem ANDROID_HOME=/usr/local/share/android-commandlinetools`
- Full test run (what CI runs): `./gradlew testDebugUnitTest :shared:testAndroidHostTest`

## Review Focus

1. The output reports no rates, or is not HDMI (phone speaker, Bluetooth, USB): only 48000 is advertised. (Task 4)
2. A 24-bit stream whose decoder returns 16-bit: audio plays at correct pitch and level, never noise. (Task 3)
3. Full-scale and over-range float samples clamp, never wrap. (Task 2)
4. Skip, seek or clear while a rate change waits for the old audio: playback moves on, the decoder does not stall. (Task 8)
5. Codec preference changed while a hi-res connection is live: no `format` request that pins one rate. (Task 6)

---

### Task 0: Baseline

- [ ] **Step 1:** `git checkout -b feature/hires-output`
- [ ] **Step 2:** Run the full test run. Expected: `BUILD SUCCESSFUL` (the first run downloads JDK 21 and Gradle). If anything fails before any change, stop and report it.

### Task 1: Measure a rate change on the Shield (needs the user; only gates Task 8)

Tasks 2-7 can proceed meanwhile.

**Files:**
- Modify: `tools/hdmi-rate-test/MainActivity.java` (throwaway, stays untracked)
- Create: `tools/hdmi-rate-test/build.sh`

- [ ] **Step 1:** Add buttons `Switch: overlap` and `Switch: close first`. Each plays 44.1 kHz float for 5 s, then moves to 192 kHz float. Overlap opens and starts the new track, then releases the old one 1 s later. Close first releases, then opens. The new track plays eight 100 ms beeps, one every 250 ms, each a semitone higher, then a steady tone, so the listener can say which beep was heard first.
- [ ] **Step 2:** In both modes log, under tag `HdmiRateTest`: ms from `play()` to the first `getTimestamp()` with `framePosition > 0`, and `AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE`.
- [ ] **Step 3:** `build.sh` runs, in order: `javac --release 17` against `platforms/android-36/android.jar`, `d8 --min-api 29`, `aapt2 link`, add `classes.dex`, `zipalign -f 4`, `apksigner sign` with a generated throwaway keystore (build-tools 36.0.0). Run it. Expected: `apksigner verify` prints `Verifies`.
- [ ] **Step 4:** Ask the user to install it, run both buttons, and report for each: rate shown on the receiver, first beep heard, and the logcat lines.
- [ ] **Step 5:** Record the result in the spec under "Changing rate". If overlap ends with the receiver at 192 kHz and loses no more than close first, **skip Task 8**.

### Task 2: 24-bit PCM to AudioTrack below API 31

**Files:**
- Create: `android/player/src/main/java/com/sendspindroid/sendspin/audio/PcmConvert.kt`
- Modify: `android/player/.../sendspin/audio/AudioTrackSink.kt`, `android/player/.../sendspin/SyncAudioPlayer.kt` (`defaultSinkFactory`, `initialize`)
- Test: `android/player/src/test/java/com/sendspindroid/sendspin/audio/PcmConvertTest.kt`

**Interfaces — Produces:**
- `object PcmConvert` with `fun packed24ToFloat(src: ByteArray, offset: Int, size: Int, dst: FloatArray): Int` (returns samples), `fun floatLeToPacked24(src: ByteArray): ByteArray`, `fun pcm16ToPacked24(src: ByteArray): ByteArray`
- `fun trackEncodingFor(bitDepth: Int, sdk: Int): Int?` in the same file: 16 -> `ENCODING_PCM_16BIT`; 24 -> `ENCODING_PCM_24BIT_PACKED` from 31, else `ENCODING_PCM_FLOAT`; 32 -> `ENCODING_PCM_32BIT` from 31, else null
- `AudioTrackSink(track, bytesPerFrame, packed24AsFloat: Boolean = false)`

- [ ] **Step 1: Write the failing tests** (all samples little-endian)

```kotlin
@Test fun `packed 24 bit converts to float exactly`() {
    val src = byteArrayOf(-1, -1, 127, 0, 0, -128, 1, 0, 0)
    val dst = FloatArray(3)
    assertEquals(3, PcmConvert.packed24ToFloat(src, 0, src.size, dst))
    assertArrayEquals(floatArrayOf(8388607f / 8388608f, -1f, 1f / 8388608f), dst, 0f)
    assertArrayEquals(src, PcmConvert.floatLeToPacked24(floatBytes(dst)))
}
@Test fun `over-range floats clamp`() {
    assertArrayEquals(byteArrayOf(-1, -1, 127, 0, 0, -128),
        PcmConvert.floatLeToPacked24(floatBytes(floatArrayOf(1.5f, -1.5f))))
}
@Test fun `16 bit pads to 24 bit`() {
    assertArrayEquals(byteArrayOf(0, 0x34, 0x12), PcmConvert.pcm16ToPacked24(byteArrayOf(0x34, 0x12)))
}
@Test fun `encodings by api level`() {
    assertEquals(AudioFormat.ENCODING_PCM_FLOAT, trackEncodingFor(24, 30))
    assertEquals(AudioFormat.ENCODING_PCM_24BIT_PACKED, trackEncodingFor(24, 31))
    assertNull(trackEncodingFor(32, 30))
}
```

`floatBytes` is a test helper writing a `FloatArray` into a little-endian `ByteArray`.

- [ ] **Step 2:** `./gradlew :player:testDebugUnitTest --tests '*PcmConvertTest'`. Expected: compilation failure, `PcmConvert` unresolved.
- [ ] **Step 3:** Implement. float -> int24 is `(f * 8388608f).roundToInt().coerceIn(-8388608, 8388607)`.
- [ ] **Step 4:** In `AudioTrackSink.write`, when `packed24AsFloat`, convert into a reused `FloatArray`, call `track.write(floats, 0, n, AudioTrack.WRITE_BLOCKING)`, and return `written * 3` (negative codes unchanged), so callers keep counting source bytes.
- [ ] **Step 5:** Use `trackEncodingFor` in both `initialize` and `defaultSinkFactory`. The size passed to `AudioTrack` (min-buffer query and `setBufferSizeInBytes`) is in track bytes: 4 per sample when float. `AudioTrackSink.bytesPerFrame` stays the source value (6).
- [ ] **Step 6:** Run the step 2 command, then `./gradlew :app:testDebugUnitTest --tests '*SyncAudioPlayer*'`. Expected: PASS.
- [ ] **Step 7:** Commit `feat(player): play 24-bit PCM as float below API 31`

### Task 3: FLAC decodes at 24-bit

**Files:**
- Modify: `android/player/.../sendspin/decoder/FlacDecoder.kt`, `AudioDecoderFactory.kt`
- Test: `android/player/src/test/java/com/sendspindroid/sendspin/decoder/FlacOutputTest.kt`

**Interfaces — Consumes:** `PcmConvert` (Task 2). **Produces:**
- `internal fun toStreamDepth(pcm: ByteArray, outputEncoding: Int, bitDepth: Int): ByteArray` in `FlacDecoder.kt`
- `AudioDecoderFactory.flacSupportsFloatOutput(): Boolean`

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun `float output of a 24 bit stream is packed`() =
    assertEquals(6, toStreamDepth(ByteArray(8), AudioFormat.ENCODING_PCM_FLOAT, 24).size)
@Test fun `16 bit output of a 24 bit stream is padded`() =
    assertArrayEquals(byteArrayOf(0, 0x34, 0x12),
        toStreamDepth(byteArrayOf(0x34, 0x12), AudioFormat.ENCODING_PCM_16BIT, 24))
@Test fun `16 bit stream is untouched`() {
    val pcm = byteArrayOf(1, 2, 3, 4)
    assertSame(pcm, toStreamDepth(pcm, AudioFormat.ENCODING_PCM_16BIT, 16))
}
```

- [ ] **Step 2:** `./gradlew :player:testDebugUnitTest --tests '*FlacOutputTest'`. Expected: `toStreamDepth` unresolved.
- [ ] **Step 3:** Implement. In `configureFormat`, when `bitDepth > 16`: set `KEY_PCM_ENCODING` to `ENCODING_PCM_FLOAT` and `KEY_MAX_INPUT_SIZE` to 262144. Override `decode` and `drain` to map every `DecodedAudio` through `toStreamDepth`, reading `outputFormat?.getInteger(KEY_PCM_ENCODING)` and taking 16-bit when the key is absent. At `bitDepth` 16 nothing is set and nothing converted.
- [ ] **Step 4:** `flacSupportsFloatOutput` configures and starts a throwaway FLAC decoder asking for float, returns true only if its `outputFormat` says float, releases it, and returns false on any exception. Cache the result.
- [ ] **Step 5:** Run the step 2 command. Expected: PASS.
- [ ] **Step 6:** Commit `feat(player): decode FLAC at the stream's bit depth`

### Task 4: Advertised hi-res formats

**Files:**
- Modify: `android/shared/src/commonMain/kotlin/com/sendspindroid/sendspin/protocol/message/MessageBuilder.kt`
- Create: `android/player/src/main/java/com/sendspindroid/sendspin/audio/OutputCapabilities.kt`
- Test: `android/shared/src/androidHostTest/.../MessageBuilderTest.kt`, `android/player/src/test/java/com/sendspindroid/sendspin/audio/OutputCapabilitiesTest.kt`

**Interfaces — Produces:**
- `MessageBuilder.buildHiResFormats(sampleRates: List<Int>, flacBitDepths: List<Int>, isCodecSupported: (String) -> Boolean): List<FormatEntry>` (PCM depths are always 24, 16)
- `OutputCapabilities.hiResRates(deviceRates: IntArray, accepts: (Int) -> Boolean): List<Int>` and `OutputCapabilities.hiResRates(context: Context): List<Int>`

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun buildHiResFormats_flacThenPcm_24First_rateOrder() {
    val f = MessageBuilder.buildHiResFormats(listOf(44100, 48000, 192000), listOf(16, 24)) { true }
    assertEquals(listOf("flac", "pcm"), f.map { it.codec }.distinct())
    assertEquals(listOf(48000, 44100, 192000), f.map { it.sampleRate }.distinct())
    assertEquals(listOf(24, 16), f.take(2).map { it.bitDepth })
    assertEquals(12, f.size)
}
@Test fun buildHiResFormats_noRates_is48k() =
    assertEquals(setOf(48000),
        MessageBuilder.buildHiResFormats(emptyList(), listOf(16)) { true }.map { it.sampleRate }.toSet())

@Test fun `only known rates the output takes`() = assertEquals(listOf(44100, 96000),
    OutputCapabilities.hiResRates(intArrayOf(32000, 44100, 96000, 192000)) { it != 192000 })
@Test fun `no reported rates means 48k`() =
    assertEquals(listOf(48000), OutputCapabilities.hiResRates(intArrayOf()) { true })
```

24 goes first because Music Assistant takes the first entry's depth for a track at the first entry's rate.

- [ ] **Step 2:** `./gradlew :shared:testAndroidHostTest --tests '*MessageBuilderTest' :player:testDebugUnitTest --tests '*OutputCapabilitiesTest'`. Expected: unresolved references.
- [ ] **Step 3:** Implement. Rate order: 48000, 44100, 96000, 88200, 192000, 176400.
- [ ] **Step 4:** The `Context` overload reads only output devices of type `TYPE_HDMI`, `TYPE_HDMI_ARC` or `TYPE_HDMI_EARC` (API guarded). No such device returns `[48000]`. From API 29, `accepts` is `AudioTrack.isDirectPlaybackSupported` for float stereo with media attributes; below 29 it is `true`.
- [ ] **Step 5:** Run the step 2 command. Expected: PASS.
- [ ] **Step 6:** Commit `feat(protocol): build a hi-res format list from the output's rates`

### Task 5: Cap buffers in bytes

**Files:**
- Modify: `android/shared/.../protocol/SendSpinProtocol.kt` (`object Buffer`), `MessageBuilder.calculateBufferCapacity`, `android/player/.../playback/SendSpinEngine.kt` (`createPlayer`)
- Test: `MessageBuilderTest.kt`, `android/player/src/test/java/com/sendspindroid/playback/SendSpinEngineTest.kt`

**Interfaces — Produces:** `SendSpinProtocol.Buffer.MAX_BYTES = 32 * 1024 * 1024`

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun `the decoded queue is capped in bytes at hi-res`() {
    engine.onStreamStart("pcm", 192_000, 2, 24, null)
    dispatcher.scheduler.advanceUntilIdle()
    assertEquals(5_592_405L, queueCaps.single())
}
@Test fun calculateBufferCapacity_cappedAt32MiB() = assertEquals(33_554_432,
    MessageBuilder.calculateBufferCapacity(listOf(MessageBuilder.FormatEntry("pcm", 192000, 2, 24)), 35))
```

- [ ] **Step 2:** Run both test classes. Expected: FAIL (13440000 and 40320000).
- [ ] **Step 3:** `maxSamples = min(today's value, MAX_BYTES / (channels * bitDepth / 8))`; `calculateBufferCapacity` coerces to at most `MAX_BYTES`.
- [ ] **Step 4:** Run again. Expected: PASS, including the existing `the decoded queue is capped in normal mode too`.
- [ ] **Step 5:** Commit `feat(player): cap audio buffers in bytes`

### Task 6: The setting, end to end

**Files:**
- Modify: `android/player/.../sendspin/SendSpinHost.kt`, `SendSpin.kt` (`getSupportedFormats`, `setPreferredCodec`), `playback/SendSpinEngine.kt`, `sendspin/SyncAudioPlayer.kt`
- Modify: `android/app/.../UserSettings.kt`, `AppSendSpinHost.kt`, `playback/PlaybackService.kt` (engine construction), `ui/settings/SettingsViewModel.kt`, `ui/settings/SettingsScreen.kt`, `res/values/strings.xml`
- Test: `android/app/src/test/java/com/sendspindroid/UserSettingsHiResTest.kt`, `android/app/src/test/java/com/sendspindroid/sendspin/SendSpinHiResTest.kt`

**Interfaces — Consumes:** Tasks 3 and 4. **Produces:**
- `SendSpinHost`: `val hiResAudio: Boolean get() = false`, `fun hiResSampleRates(): List<Int> = listOf(48_000)`
- `UserSettings.hiResAudio: Boolean` (key `hires_audio`, default false), `UserSettings.hiResSampleRates(): List<Int>`
- `SendSpinEngine(..., hiRes: () -> Boolean = { false })`
- `SyncAudioPlayer(..., lowLatency: Boolean = true)`

- [ ] **Step 1: Write the failing tests.** `UserSettingsHiResTest`, set up like `UserSettingsServerColorsTest`: default is false, and a set value is read back. `SendSpinHiResTest`, constructing the client like `SendSpinClientConnectionStateTest` and reaching the protected and private members by reflection: with a host whose `hiResAudio` is true and `preferredCodec()` is `"opus"`, `getSupportedFormats()` contains no `opus`; after a hello, `setPreferredCodec("pcm")` leaves `preferredFormat` null. With `lowMemoryMode` also true, every entry is 48000 Hz and 16-bit.
- [ ] **Step 2:** `./gradlew :app:testDebugUnitTest --tests '*HiRes*'`. Expected: unresolved `hiResAudio`.
- [ ] **Step 3:** `getSupportedFormats`: when `host.hiResAudio && !lowMemoryMode`, call `buildHiResFormats(host.hiResSampleRates(), if (flacSupportsFloatOutput()) listOf(24, 16) else listOf(16), ::isCodecSupported)`. Record that this connection advertised hi-res, and make `setPreferredCodec` return early while it did.
- [ ] **Step 4:** `createPlayer` passes `lowLatency = !hiRes()` through the `newPlayer` factory (add the parameter to the factory type and to the test's lambda). `defaultSinkFactory` requests `PERFORMANCE_MODE_LOW_LATENCY` only when `lowLatency`, else `PERFORMANCE_MODE_NONE`.
- [ ] **Step 5:** UI: a `SwitchPreference` under the codec row. Title `Hi-res audio`; summary `Play each track at its own sample rate, up to 192 kHz 24-bit, over HDMI. Applies from the next connection.` While on, the codec row's summary reads `Set by Hi-res audio`.
- [ ] **Step 6:** Full test run. Expected: PASS.
- [ ] **Step 7:** Commit `feat: add the Hi-res audio setting`

### Task 7: Sync correction at every rate

**Files:**
- Test: `android/app/src/test/java/com/sendspindroid/sendspin/SyncAudioPlayerRateTest.kt`

- [ ] **Step 1:** Write tests, building the player as `SyncAudioPlayerLoopTest.newPlayer` does. For rates 44100, 48000, 88200, 96000, 176400, 192000 the private `correctionFrames` is 1, 1, 2, 2, 4, 4. At 192000 Hz, 24-bit: `bytesPerFrame` is 6, and a queued 20 ms chunk (3840 frames, 23040 bytes) reaches the `FakeAudioSink` in writes whose sizes are multiples of 6.
- [ ] **Step 2:** `./gradlew :app:testDebugUnitTest --tests '*SyncAudioPlayerRateTest'`. Expected: PASS. A failure is a real bug: fix it in `SyncAudioPlayer` before going on.
- [ ] **Step 3:** Commit `test(player): cover sync correction above 48 kHz`

### Task 8: Close before opening on a rate change (skip if Task 1 says so)

**Files:**
- Modify: `android/player/.../playback/SendSpinEngine.kt` (`switchOutputFormat`)
- Test: `SendSpinEngineTest.kt`

**Interfaces — Consumes:** `hiRes` (Task 6).

- [ ] **Step 1: Write the failing tests** (`hiRes` is a test var passed to the engine; release and creation are recorded in `events`; advance with `advanceTimeBy`, since `advanceUntilIdle` never returns while the engine waits)
  - `with hi-res on, a rate change releases the old output before the new one opens`: 44100 then 192000 in place; only one player while `hasPlayedOut()` is false; once true, `players[0]` is released and then `player=1` is created.
  - `a clear while a rate change waits switches at once`: `onStreamClear()` leads to release then creation without `hasPlayedOut()`.
  - `a new stream while a rate change waits creates no extra player`: `onStreamEnd()` plus a 96000 start gives exactly one more player, at 96000.
  - `a depth change at the same rate still overlaps`.
  - `with hi-res off a rate change still overlaps`.
- [ ] **Step 2:** `./gradlew :player:testDebugUnitTest --tests '*SendSpinEngineTest'`. Expected: the first two FAIL.
- [ ] **Step 3:** The engine remembers the current player's rate. When `hiRes()` and the rate differs, `switchOutputFormat` keeps the old player as `player` (so pause, mute and volume still reach it) and waits in `RETIRED_POLL_MS` steps until `hasPlayedOut()`, or `decodeGeneration` or `streamEpoch` changes; after playing out it also waits `RETIRED_TAIL_MS`. A changed epoch returns without creating. Otherwise release, then `createPlayer`.
- [ ] **Step 4:** Run again. Expected: PASS.
- [ ] **Step 5:** Commit `fix(player): do not overlap outputs across a rate change in hi-res`

### Task 9: Verify on the Shield, then document

**Files:**
- Modify: `README.md`, `CLAUDE.md` ("Audio Format" and "Android Deviations")

- [ ] **Step 1:** `./gradlew assembleDebug`. Expected: `BUILD SUCCESSFUL`. Give the user the APK path; they install it.
- [ ] **Step 2:** With the setting on, the user plays 44.1, 96 and 192 kHz 24-bit tracks in one playlist and reports the receiver's rate for each, how much of each new track's start is lost, and any glitches. Collect `adb logcat` for `AudioTrack initialized`, `Stream started`, `FlacDecoder` and sync stats over at least 10 minutes at 192 kHz. Expected: `bits=24`, `bitDepth` 24 on the track, no repeating resyncs, no underruns.
- [ ] **Step 3:** With the setting off, confirm a track plays as before (Opus, 48 kHz).
- [ ] **Step 4:** Document the setting, the float path below API 31, and what was and was not verified.
- [ ] **Step 5:** Commit `docs: describe hi-res output`
