# Hi-res output that follows each track (up to 192 kHz / 24-bit)

Status: draft, awaiting approval.

## Intent

Play what the server has, at the track's own sample rate and bit depth, from an
NVIDIA Shield (Android 11) over HDMI to an audio receiver. Playlists mix rates.
Hi-fi comes first; synchronised playback with other players comes later and must
not be broken by this work.

## Goals

- A 44.1 kHz track reaches the receiver at 44.1 kHz and a 192 kHz track at
  192 kHz, with no action between them.
- 24-bit sources keep 24 bits through decode and output.
- Sync correction keeps working at every advertised rate.

## Non-goals

- Multichannel, bitstream passthrough, 32-bit integer sources.
- Android 14 "bit-perfect" USB output.
- Measuring or tuning multi-player sync at high rates (later work).

## Anti-goals

- Claiming hi-res while Android resamples on the way out.
- Any change in behaviour for someone who has not turned the feature on.

## What has been verified

| Fact | How |
|---|---|
| Music Assistant changes rate between tracks on its own | `sendspin-cli` on a Mac: a playlist advanced from 44.1 kHz/24-bit FLAC to 192 kHz/24-bit FLAC |
| It picked 24-bit although 16-bit was listed first | Same run |
| The Shield outputs 44.1, 48, 88.2, 96, 176.4 and 192 kHz unchanged | Throwaway test app, float PCM, default performance mode; rates read on the receiver |

Not verified: low-latency performance mode (which the app requests today),
16-bit tracks in the test app, bit-exact samples (only the rate was read), a
rate change while another track is still open, and a 96 kHz track from the
server.

## Constraints

- Android's 24-bit and 32-bit integer PCM needs API 31. The Shield is API 30, so
  24-bit goes out as float, which holds 24-bit samples exactly.
- MediaCodec decodes FLAC to 16-bit unless asked otherwise.
- Opus is 48 kHz only.
- `client/hello` is sent once per connection, so the advertised formats are fixed
  until a reconnect.

## Approaches

| Approach | Gets | Costs |
|---|---|---|
| A. A setting that fixes one rate | Predictable, simple | Everything else is resampled |
| B. Automatically pick the output's highest rate | No setting | Upsamples most content; trusts what the box reports |
| **C. Advertise every rate, let the server pick per track** | Native rate and depth for each track | Rate changes on the HDMI link; depends on the server matching the source |

**C was chosen**, for hi-fi first. The server was then seen to match the source.

## How

Items marked (proposed) were not discussed and are open to change.

### Turning it on (proposed)

A "Hi-res audio" setting, off by default. Off keeps today's behaviour exactly.
On, it replaces the codec preference: FLAC first, then PCM, no Opus. It takes
effect on the next connection.

It is opt-in because a phone would pay the bandwidth and memory only for Android
to resample.

### What is advertised

- Rates: those of 44.1, 48, 88.2, 96, 176.4 and 192 kHz that the current output
  reports and accepts. If it reports none, 48 kHz only.
- Order (proposed): 48, 44.1, 96, 88.2, 192, 176.4. This only decides what the
  server falls back to when it cannot match a track.
- Depths: 24 and 16. Not 32: float cannot carry 32-bit integers without loss.
- Stereo only, as now.

### Decode and output

- FLAC: ask the decoder for float or 24-bit output according to the stream's
  `bit_depth`, and read back the encoding it actually produces. If a device only
  produces 16-bit, do not advertise 24-bit FLAC there.
- Below API 31, convert 24-bit to float at the `AudioSink` boundary, so the
  queue and the frame-based sync correction stay as they are (proposed).

### Changing rate

Today a format change starts a second player beside the first, so the two
overlap and there is no gap. HDMI carries one rate, so with hi-res on, two open
tracks at different rates may get one of them resampled. Proposed: on a rate
change, let the old audio play out, release the track, then open the new one.

This costs a gap, and the receiver needs a moment to lock to the new rate. Start
gating drops audio that is late, so **the first fraction of a second of a track
at a new rate may be lost.** How much is unknown; it is the first thing to
measure. Same-rate changes keep today's behaviour.

The Mac run logged `stream/end` then `stream/start` at the rate change. On that
path the app already releases the old player before creating one in the new
format (`SendSpinEngine.onStreamStart`), so the proposal above only changes the
in-place format change. Both must be measured. It is not known whether
`stream/end` arrives after the old track's last audio has played or cuts it off.

### Memory

The decoded queue is capped in seconds (70 s). At 192 kHz / 24-bit that is about
80 MB packed, or 108 MB as 32-bit samples. Cap it in bytes as well (proposed:
32 MB); compressed audio still waits encoded. `buffer_capacity` follows the
highest advertised PCM rate, about 40 MB, and needs the same cap.

### Performance mode

With hi-res on, request the default performance mode, the one that was tested
(proposed). Check that `AudioTrack.getTimestamp()` stays usable for sync on
that path.

## Order of work

1. Measure a rate change on the Shield: overlap versus release-then-open, and how
   much audio is lost. Settles "Changing rate".
2. 24-bit FLAC decode and float output.
3. Setting and advertised formats.
4. Rate-change handling.
5. Memory cap.
6. Sync tests at 44.1, 96 and 192 kHz (every player test runs at 48 kHz today),
   then README and CLAUDE.md.

## Left to the builder

Where the setting sits in the UI, how the output's rates are queried, what to do
when the output route changes while connected, and where the conversion code
lives.
