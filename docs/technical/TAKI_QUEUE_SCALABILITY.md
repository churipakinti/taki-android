# Queue scalability: why large queues stall, and what was measured

Dates: 2026-11-14 and 2026-11-15. Device: Pixel 7 (Android 17). Media3 1.10.1. Baseline code: `811dd3f3`.

`MAX_QUEUE_SIZE` is 100 and stays at 100 in everything described here. This document records the evidence gathered
before changing it.

## 1. The question

The playback queue is limited to 100 tracks (`MediaPlayerManager.MAX_QUEUE_SIZE`). The limit was introduced on
2026-08-13 (`f7cff68a`) after a real ANR: a 5,517-track album was loaded and the app was switched to Offline. The
limit has user-visible costs (a long playlist stops after 100 tracks; Shuffle only draws from the first 100), so the
cause of the ANR had to be established before deciding how to lift it.

## 2. Mechanism

Confirmed in the Media3 1.10.1 bytecode:

- On every timeline change `MediaSessionLegacyStub` converts the whole queue and calls `MediaSessionCompat.setQueue()`.
  There is no truncation. This is what Android Auto, Bluetooth and other legacy controllers read.
- Each queue item carries a copy of the item's `MediaMetadata.extras`. `Track.toMediaItem()` puts about 25 fields
  there.
- The publication is gated by `COMMAND_GET_TIMELINE` in the commands of the media notification controller
  (`MediaSessionLegacyStub.isQueueEnabled()`), so it can be switched off through the public API. This was not needed
  and is not used.

The cost of one publication grows with the queue. What stalls the main thread is therefore the **number of
mutations**, each of which republishes everything. The original ANR removed thousands of tracks one at a time.

## 3. Harness

- `:queue-benchmark` is a test-only Gradle module. No module depends on it; it cannot reach a debug or release build.
  Its instrumentation APK has its own package and uses a private ExoPlayer and session, never an installed Taki
  build. See `queue-benchmark/README.md` for how to run it and read the output.
- `QueueScalabilityCharacterizationTest` (JVM) pins what the limit does today and counts timeline changes per removal
  strategy.

## 4. Baseline measurements

Main-thread milliseconds on the Pixel 7. Two full runs agreed, mostly within about 15%; the second run is shown.
"Session" publishes the full queue to the platform session; "no queue sync" is a session whose player hides its
timeline.

Building the queue:

| Tracks | ExoPlayer alone, one call | Session, one call | Session, chunks of 200 |
|---:|---:|---:|---:|
| 500 | 47 | 47 | 231 |
| 5,000 | 109 | 347 | 19,660 |
| 10,000 | 236 | 1,071 | 35,043 |

Removing every track except the playing one:

| Tracks | Two range removals, session | One by one, ExoPlayer alone | One by one, session |
|---:|---:|---:|---:|
| 100 | 7 | 36 | 391 |
| 500 | 18 | 96 | 7,186 in a single turn |
| 5,000 | 223 | about 1.8 per removal | about 337 per removal |
| 10,000 | 410 | about 6 per removal | about 873 per removal |

Above 1,000 tracks the one-by-one loop was stopped after 20 to 300 removals; those cells are cost per removal.

One full-queue publication (session minus no queue sync, one-call build, first run): about 35 ms at 500 tracks,
about 255 ms at 5,000, about 855 ms at 10,000. With title, artist and album only it is roughly a third of that.

Other results:

- A legacy observer (a platform `MediaController`) received the complete queue at every size. The parcelled queue was
  19.4 MB at 10,000 tracks with today's metadata and 5.8 MB with light items.
- A scattered keep-set handled in four mutations (drop both sides of the playing item, re-add the survivors) left the
  playing item current and the player ready at every size.
- Java heap for a built queue of 10,000: about 25 MB with ExoPlayer alone, about 40 MB with session and observer.
- Persistence (Java serialization of `Track` through `AtomicFile`): 343 ms and 2.3 MB at 5,000 tracks, 630 to 726 ms
  and 4.6 MB at 10,000. A cursor-only write is 1 ms and 148 bytes at any size.
- An unbounded one-by-one removal of 4,999 tracks in a single main-thread turn against ExoPlayer alone ran out of
  heap (256 MB).

## 5. Limits of these measurements

- Synthetic items and one-second silent tracks. Short tracks make ExoPlayer buffer many items ahead, which inflates
  the settled times after `prepare()`; blocking times and per-publication costs are not affected.
- The harness sends no input, so it cannot raise a real ANR. A single turn over 5,000 ms is the proxy.
- The observer is a platform `MediaController` in the test process, not Android Auto itself.
- One device. Taki's own listeners (playlist publish, persistence) are not part of the synthetic numbers.

## 6. Conclusions

- Queue size alone is cheap for ExoPlayer. The stall comes from repeating the full-queue publication.
- Building in chunks, the method in use until now, is the slow path at large sizes.
- The complete queue can stay visible to legacy controllers as far as the ANR is concerned, provided mutations are
  batched. The remaining cost is steady state: every timeline change republishes everything, which is cheap to
  roughly 1,000 tracks (interpolated) and a visible stall per track change beyond that.
