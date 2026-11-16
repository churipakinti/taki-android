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

## 7. Batched mutations (2026-11-15)

Queue changes are now made in as few player mutations as possible. `MAX_QUEUE_SIZE` is unchanged.

| Operation | Before | Now |
|---|---|---|
| Replace the queue when the start is known (Play, a tapped track) | `clearMediaItems()` + chunked `addMediaItems()` + seek | one `setMediaItems(items, startIndex, position)` |
| Append, play next | chunked `addMediaItems()` | one `addMediaItems()` |
| Leaving a server (`removeIncompleteTracksFromPlaylist`) | one `removeMediaItem()` per track | `removeMediaItems()` per run of adjacent tracks |
| Android Auto shuffle button | chunked `addMediaItems()` | one `addMediaItems()` |

The decisions are pure functions in `MediaPlayerManager.kt` (`atomicQueueStartIndex`, `planQueueRemoval`,
`contiguousRanges`), covered by `QueueBatchedMutationTest`.

Where batching is deliberately not applied:

- **Whole-queue Shuffle, and requests that only load the queue**, keep clear-then-add (two mutations). The first
  shuffled track is only known once the queue is loaded, and nothing may sound before that.
- **Jukebox** keeps its previous paths: its `setMediaItems()` issues a remote skip, which starts playback on the
  server, and it has no range removal.
- **A scattered keep-set** is rebuilt around the playing item (four mutations) only when that is fewer mutations than
  the ranges would be, the playing item survives, and Shuffle is off. With Shuffle on, re-inserted tracks would get a
  new place in the shuffle order, so ranges are used.

Behavior that changed: replacing a queue no longer passes through an empty queue (and no longer writes an empty
saved state in between), and a tapped track is positioned together with the queue instead of by a later seek.

Checked inside Taki on the Pixel 7, with real albums:

| Scenario | Result |
|---|---|
| Play an album (13 tracks) | Playing 445 ms after the tap, no intermediate empty queue |
| Tap a track in another album while playing | Starts on that track directly, no extra seek |
| Tap the only track of a single-track album while playing | Replaces the queue and plays |
| Shuffle an album, three times | Random first track each time |
| Online to Offline with a 30-track queue playing | 2 range removals; before the change, 29 timeline changes over 426 ms. The playing track kept playing in both |
| Cold-start restore of a 30-track queue | Index and position restored |

At the current limit the construction path was already a single add (the chunk size was 200, the limit 100); the gain
today is in removal and in the missing clear step. The large differences in section 4 only apply once the limit moves.

## 8. Track conversion cost

Converting tracks to media items (`Track.toMediaItem()`) happens before the queue reaches the player, off the main
thread. Profiled on the Pixel 7 with a throwaway build (no profiling code was committed):

| Tracks | Cold start (real restore) | Warm |
|---:|---:|---:|
| 30 | 243 to 267 ms | 41 to 57 ms |
| 100 | not measured | 129 to 157 ms |
| 300 | not measured | 374 to 429 ms |
| 1,000 | not measured | 1,329 to 1,472 ms |

It is linear, about 1.4 ms per track when warm. About 62% of that is `Settings.maxBitRate`, evaluated once per track
(several `ConnectivityManager` calls and a preference read, with the same result for the whole batch); about 13% is
formatting the `created` date; the rest is the item itself, the artwork URI, the file path and the cache. It delays
the start of playback but cannot cause an ANR. It is negligible at 100 tracks and would be seconds beyond 1,000.

### 8.1 One bitrate evaluation per list (2026-11-15)

Lists are now converted through `MediaItemBatch` / `List<Track>.toMediaItems()` (`MediaItemConverter.kt`), which reads
`Settings.maxBitRate` once, when the first track that is not already cached is converted. Single-track
`Track.toMediaItem()` is unchanged. The list sites are `MediaPlayerManager.addToPlaylistLocked()`,
`PlaybackState.toMediaItemsWithStartPosition()` and the list-building code in `MediaLibrarySessionCallback`.

Warm conversion on the Pixel 7, old and new build measured alternately the same day (median of 4 samples, min to
max in brackets):

| Tracks | Before | After | Change |
|---:|---:|---:|---:|
| 30 | 30 ms (28 to 38) | 9 ms (9 to 9) | -71% |
| 100 | 109 ms (99 to 129) | 28 ms (26 to 29) | -75% |
| 300 | 348 ms (311 to 379) | 81 ms (76 to 85) | -77% |
| 1,000 | 1,145 ms (1,100 to 1,168) | 255 ms (247 to 260) | -78% |

That is about 1.1 ms per track before and about 0.26 ms after. (The "before" figures are lower than in the table
above, taken a day earlier; the comparison within one day is the reliable one.) At 1,000 tracks the bitrate read went
from about 702 ms to about 2 ms. What remains, in order: building the item and its extras (about 137 ms per 1,000,
of which formatting the `created` date is about 85 ms), the artwork URI (about 47 ms), the file path (about 40 ms)
and the cache (about 25 ms). The cold-start restore of 30 tracks stays dominated by start-up contention (118 to
276 ms in two runs, against 239 to 328 ms before).

The only behavior difference: every track of one list now carries the same bitrate. Before, a network change in
the middle of a conversion could give the first tracks one bitrate and the rest another.

### 8.2 Separate concern: the bitrate is fixed when the queue is built

This is not changed by 8.1 and is not a conversion-cost problem. The stream bitrate is chosen from the network at
the moment a track is converted and is written into the item's source (`id|bitrate|path`). The player's resolver
(`PlaybackService.resolver`) uses that stored value. A queue built on Wi-Fi therefore keeps streaming its remaining
tracks at the Wi-Fi bitrate after the phone moves to mobile data, ignoring the mobile limit, and the reverse; cached
items (`MediaItemConverter.mediaItemCache`, 10 minutes) and the restored queue behave the same way.

Adapting to the network during an existing queue is an architectural decision of its own: where the bitrate is
decided (conversion time or stream-open time), how a track keeps one bitrate for all its range requests so seeks stay
valid on transcoded streams, and what the item source should carry. It needs its own design and tests and is
deliberately left out of the queue scalability work.

## 9. Follow-up items

Not verified on a device:

1. **Scattered removal inside Taki.** The four-mutation rebuild was not exercised in the app: the test queue had no
   downloaded tracks, so every removal was two ranges. It is covered by `QueueBatchedMutationTest` (fake player) and
   by the benchmark on a real ExoPlayer, where the playing item stayed current and ready. To verify: download every
   other track of an album, play it with Shuffle off, switch to Offline.
2. **Android Auto.** No head unit was connected. The Android Auto shuffle button now re-adds the reshuffled queue in
   one call; the existing Android Auto unit tests pass. To verify: press Shuffle in the head-unit emulator with a
   queue of more than two tracks. Jukebox was not run on a device either; its paths are unchanged.

Known risks and observations:

3. **Request ordering during start-up.** A rebuild issues two `addMediaItems()` calls in a row.
   `MediaLibrarySessionCallback.supersedePending()` cancels a playback request that is still resolving when a newer
   one arrives. Both calls resolve immediately once the playback infrastructure is ready, so they do not collide in
   normal use; a server switch during the first seconds after a cold start (while `requestPlayback()` is still
   waiting for the infrastructure) could cancel the first of the two and lose the tracks before the playing one.
   Not observed. A fix belongs in the session callback, not in the removal code.
4. **Shuffle order is computed on an empty queue.** On a whole-queue Shuffle, `MediaPlayerManager` publishes
   `RxBus.ShufflePlay(reshuffleAll = true)` in the same main-thread turn as the `addMediaItems()` call.
   `PlaybackService` handles it before the items have reached its player, builds an order for zero items (logged as
   an empty "New Shuffle order"), and the order actually used is the one ExoPlayer assigns itself when the items
   arrive. The result is still random, so nothing is audibly wrong, but the order the app believes it set is not the
   one in effect. This predates the batching work (the call sequence is the same as before).

Before the limit can be raised:

5. The rest of the conversion cost in section 8.1 (date formatting first), if lists far beyond 1,000 tracks are to
   start promptly.
6. The steady-state publication cost in section 6 (per track change), by lighter item metadata and, beyond roughly
   1,000 tracks, by limiting what is published to legacy controllers.
7. Persisting the queue and the play position separately: a track change currently rewrites the whole queue file.

Separate from this work:

8. Bitrate adaptation during an existing queue (section 8.2).
