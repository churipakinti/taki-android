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
   The converter caches that made every conversion miss above 250 tracks are fixed (section 10).
6. The steady-state publication cost in section 6 (per track change), by lighter item metadata and, beyond roughly
   1,000 tracks, by limiting what is published to legacy controllers.
7. Persisting the queue and the play position separately: a track change currently rewrites the whole queue file.

Separate from this work:

8. Bitrate adaptation during an existing queue (section 8.2).

## 10. In-app baseline and the converter cache (2026-11-21)

Sections 4 to 8 were measured on a synthetic harness. Stage 0 measured the real app on the Pixel 7 with a
temporary debug build (never committed): synthetic tracks with real metadata, local silent audio, scrobbling off,
the queue limit lifted only in that build. It timed every Media3 listener callback, `publishCurrentPlaylist`, the
`MediaItem`-to-`Track` conversion, the converter caches, state saving and every main-thread message of 5 ms or more.

### 10.1 What dominates a transition

- Every full-queue operation converts each queued item back with `toTrack()`: publishing the queue, saving the
  playback state (which runs inline inside the Rx `onNext`, because `throttleLatest` passes the first item at once),
  and the Up Next list. That is 4 to 6 full passes per transition.
- The converter caches (`MediaItemConverter.mediaItemCache` and `trackCache`) held 250 entries each. A sequential
  pass over a queue larger than an LRU cache misses on every item, so above 250 tracks nearly every conversion missed.
- Media3's own legacy queue publication is small next to that: hiding the queue from the notification controller
  made no measurable difference up to 500 tracks and about 7 ms at 1,000 tracks.
- Garbage collection is not the cause (no blocking collections per transition). The allocation rate is: 35 MB per
  transition at 1,000 tracks.

### 10.2 Baseline: cache of 250 entries (production, before this change)

Median per transition (Next and jump pooled, two independent runs, 32 operations per row, the queue loaded
in the middle). Time to sound is from the command to `isPlaying`.

| Tracks | Cache hits | Conversion | Command to transition | Time to sound | Longest main-thread message | Allocated |
|---:|---:|---:|---:|---:|---:|---:|
| 250 | 100% | 7.5 ms | 12 ms | 136 ms | 27 ms | 3.9 MB |
| 251 | about 75% | 58 ms | 29 ms | 142 ms | 38 ms | 5.6 MB |
| 500 | below 1% | 262 ms | 94 ms | 263 ms | 101 ms | 18.4 MB |
| 1,000 | below 1% | 402 ms | 126 ms | 414 ms | 136 ms | 34.7 MB |

There is a discontinuity at 251 tracks: conversion goes from 7.5 ms to 58 ms with one more track. With 1,000 tracks
there were 2 main-thread messages of 100 ms or more and 5 of 50 ms or more per transition.

### 10.3 The experiment and the decision

The same runs with the cache capacity raised to 2,000 in the temporary build: conversion fell to 9 ms at 1,000
tracks, the command-to-transition latency to 13 ms, the longest message from 136 ms to 49 ms, and allocation to
8 MB per transition. The Java heap after building the queue was not larger (24.0 MB against 24.5 MB at 1,000
tracks).

The capacity is therefore a **fixed 2,000 entries** (`MediaItemConverter.CACHE_SIZE`), twice the largest queue
validated (1,000), because browse and search lists share the same caches. It is not derived from the queue size:
the capacity only bounds memory (values are held through `SoftReference`s that the collector may reclaim), entries
exist only for items actually converted, and resizing on every queue change would add state and churn for no gain.
`QueueLimitCacheGuardTest` fails if `MAX_QUEUE_SIZE` is raised above 1,000 or above half the cache capacity, so the
two are reviewed together.

Removing the redundant full-queue conversions (a later change) will not make the cache unnecessary: the Up Next
screen and the browse and search lists still convert through it.

### 10.4 What changed in `LRUCache`

The scan for the oldest entry (O(capacity) per eviction, ordered by millisecond timestamps) was replaced by an
access-ordered `LinkedHashMap` (O(1), strictly least-recently-used). Semantics kept: values held through
`SoftReference`s, a reclaimed value reads as a miss and still occupies its slot and counts as a use, entries
expire through `TimeLimitedCache` (10 minutes), every operation is synchronized. Differences:

- Replacing the value of an existing key no longer evicts an unrelated entry when the cache is full (it did).
- Entries used within the same millisecond are ordered by the real order of the calls (it was arbitrary).
- `clear()` is now synchronized with the other operations (it was not).
- A capacity that is not positive is rejected.

### 10.5 Validation of the change on the device

Production builds with the temporary instrumentation, the 250-entry build and the 2,000-entry build alternated on
the same phone, two full runs each (250, 251, 500 and 1,000 tracks, Next, previous, jumps, natural transitions).
Median per transition (Next and jump pooled):

| Tracks | Conversion | Command to transition | Time to sound | Longest message | Messages of 50 ms or more | Allocated |
|---:|---:|---:|---:|---:|---:|---:|
| 250 | 7.5 to 5.5 ms | 12.0 to 11.2 ms | 136 to 137 ms | 27 to 27 ms | 0 to 0 | 3.9 to 3.9 MB |
| 251 | 58 to 3.3 ms | 28.8 to 8.8 ms | 142 to 134 ms | 38 to 22 ms | 0 to 0 | 5.6 to 3.7 MB |
| 500 | 262 to 5.5 ms | 94 to 9.6 ms | 263 to 138 ms | 101 to 29 ms | 3 to 0 | 18.4 to 5.2 MB |
| 1,000 | 402 to 9.2 ms | 126 to 12.7 ms | 414 to 183 ms | 136 to 49 ms | 5 to 0 | 34.7 to 7.9 MB |

Run to run the medians moved by about 5% (for example the 1,000-track command latency: 14.9 and 15.4 ms in the two
runs of the new build). Starting a new queue at 1,000 tracks went from 1,150 ms to 770 ms. Steady playback with no
operation is unchanged (2 to 3 queue writes per 12 s). The residual 49 ms message at 1,000 tracks is mostly Media3's
queue publication to legacy controllers (28 ms with the queue hidden).

**Browsing or searching while a queue is loaded.** Other lists are converted through the same caches. After a queue
is built, N other items are converted and four Next operations follow:

Conversion time of the Next operations that follow the browse:

| Queue | Other items converted | 250 entries (before) | 2,000 entries (after) |
|---:|---:|---|---|
| 100 | 200 | first Next 62 ms (19% of conversions miss), then 4 ms | no effect |
| 100 | 1,000 | first Next 35 ms, then 4 ms | no effect |
| 100 | 2,500 | first Next 35 ms, then 4 ms | first Next 52 ms (the queue no longer fits next to them), then 2 ms |
| 500 | up to 1,000 | every Next about 270 ms (the queue does not fit) | no effect (4 to 6 ms) |
| 500 | 2,500 | every Next about 270 ms | first Next 65 ms, then 8 ms |

So with the new capacity a queue is only pushed out after about 2,000 other entries have been converted, and then
the cost is a single re-conversion, not a permanent miss.

**Prolonged playback.** A 1,000-track queue played for 14 minutes with a Next every 2 seconds and a 100-item browse
every 15 transitions (about 420 transitions and 2,800 browse items). Both caches filled to exactly 2,000 entries and
stayed there. The hit rate stayed at 100% (98.8% in the window where the first entries reached their 10-minute
expiry). The Java heap after a collection settled at 23 to 24 MB and did not keep growing. Native memory and the
process footprint were flat at about 51 MB and 300 MB, apart from one isolated window per run in which native memory
reached about 70 MB and returned to normal. The first soak showed a 5.5 MB rise that came from the measurement instrument's own
event log; it disappeared once the log was trimmed. Allocation stayed at about 4 MB per second throughout.

### 10.6 Still open after this change

- Each transition still converts the queue several times when the cache is warm (about 9 ms in total at 1,000
  tracks); only a later change removes those passes.
- At 1,000 tracks the longest message is 49 ms against the 50 ms budget; Media3's legacy queue publication is the
  main remaining part.
- The cache expiry is still 10 minutes: a queue untouched for that long is converted once more on its next full
  pass.
- Removing tracks that are not downloaded still checks files on the main thread (section 9).

## 11. Change 2a: skip redundant publications on source updates (2026-11-21)

### 11.1 Rule

`MediaPlayerManager.onTimelineChanged` used to rebuild the logical playlist (convert every queued item and publish it
on `RxBus.playlistPublisher`) on every timeline event. Media3 reports `TIMELINE_CHANGE_REASON_SOURCE_UPDATE` when only
what the player knows about existing items changes (a duration becomes known, seekability); on the Pixel 7, 262 of 262
source updates left the items identical. The publication is now skipped by `isRedundantSourceUpdate` only when **both**
hold: the reason is `SOURCE_UPDATE`, and the timeline has exactly the last published queue (same count, same media ids,
same order). The reason alone or the size alone is not trusted. Playlist changes (add, remove, move, replace, clear,
bulk add, restoration, controller replacement with a different queue) publish as before. `deferredPlay` still runs
before the check. Persistence, MediaSession, queue format and `MAX_QUEUE_SIZE` (100) are unchanged.

### 11.2 Measured (Pixel 7, same instrumented build with a runtime switch, before/after interleaved, 2 runs each)

| Tracks | Conversions per transition | `onTimelineChanged` | State saves per transition | Command to transition | Time to sound | Longest message |
|---:|---|---|---|---|---|---|
| 250 | 1,015 to 515 | | | unchanged | unchanged | unchanged |
| 500 | 2,016 to 1,015 | 2.7 to 0.7 ms | | unchanged | unchanged | unchanged |
| 1,000 | 4,016 to 2,015 | 4.5 to 0.9 ms | 3 to 2 (13.8 to 9.9 ms) | 15-17 ms, unchanged | 183-186 ms, unchanged | about 50 ms, unchanged |

Conversion time at 1,000 tracks: 7.6 to 4.7 ms; allocation 7.87 to 7.41 MB per transition. 162 of 162 source updates were
skipped, 12 playlist changes published; the check costs about 0.34 ms per event. With Up Next open (500 and 1,000)
conversions at 1,000 fell 6,016 to 3,015 and latency stayed within noise (Up Next itself adds about 20 ms messages,
before and after). The benefit is real but small: half the conversions and about 3 ms per transition at 1,000.

### 11.3 Behavior differences

- Fewer playlist publications and fewer state-save requests on source updates; nothing else about saving changed.
- The published list is not refreshed on a source update, so its heart/rating state can be stale; only ids are consumed
  from it (cache cleaner, Up Next triggers). Heart/rating still reach the saved queue and controllers.
- The Up Next ticker no longer bumps on source updates; it is recomputed on index and track-id changes.

### 11.4 Still open

The remaining passes are `serializeCurrentSession` conversions (versioned snapshot, not implemented). Jukebox timelines
always report `PLAYLIST_CHANGED` and are unaffected. File checks on the main thread (section 9) are unchanged.

## 12. Change 3: offline-switch cleanup lists directories instead of checking files (2026-11-21)

### 12.1 What was measured

`removeIncompleteTracksFromPlaylist` (run on the main thread when the server changes) classified every queued item
with `DownloadService.getDownloadState`. On a Pixel 7 with the plain java.io.File storage, warm, the one main-thread
message containing it took:

| Tracks | all downloaded | none downloaded | interleaved |
|---:|---|---|---|
| 100 | 45 ms | 128 ms | 106 ms |
| 500 | 106 ms | 319 ms | 232 ms |
| 1,000 | 164 ms | 568 ms | 373 ms |

About 75% of the largest figures was `File.exists()` (a missing track needs about 10 checks: every alternate extension
for the complete and the pinned file, 42 us each); most of the rest was building each track's path several times
(`getSongFile` runs three times per missing track). Media3's queue mutation (4 to 15 ms), the other listeners, planning
and the inline state save together stayed under 25 ms.

### 12.2 The change

`DownloadService.areDownloaded(tracks)` answers what `getDownloadState` would (DONE or PINNED) for a list: the in-flight
states are checked as before, and the files by `ExistingFileIndex`, which lists each parent directory once (84 album
directories of 1,000 tracks list in 2 to 4 ms) and looks candidate names up in the listing. Each path is built once and
the candidate names come from `FileUtil.downloadFileNames`, which equals `fileVariants(complete) + fileVariants(pinned)`.
It stays synchronous, on the main thread, and only the java.io.File backend uses it: the Storage Access Framework
backend already lists each parent once and remembers it, and is asked track by track as before.

### 12.3 Where a listing is not `File.exists()`, and how that is handled

A directory listing cannot say what the filesystem treats as the same name. The Pixel 7's emulated storage is
case-insensitive and also folds Unicode: with a file stored as "straße.mp3", `File.exists("STRASSE.MP3")` is true,
and likewise for a decomposed accent against a composed one, the Kelvin sign, the "fi" ligature, a final sigma and a
soft hyphen. A lowercase comparison missed all of them. So a name that is not in the listing is judged missing only
when no listed name resembles it under a deliberately coarse key (compatibility decomposition, marks and invisible
characters removed, full case folding); a name that does resemble one is asked of the filesystem (`File.exists`), so
the answer is the filesystem's own on any storage. A directory that does not exist holds nothing; one that exists but
cannot be listed is answered file by file, as before. The listing is a snapshot for one cleanup: a file created or
deleted while it runs is not seen (an individual check has the same window before its answer is used).

### 12.4 Result (Pixel 7, same APK, old and new alternated, 4 reps per cell, warm, median)

| Tracks | all downloaded | none downloaded | interleaved |
|---:|---|---|---|
| 100 | 40 to 26 ms | 108 to 32-47 ms | 92 to 42-48 ms |
| 500 | 100 to 65-75 ms | 318 to 95-97 ms | 221 to 94-105 ms |
| 1,000 | 141 to 99-105 ms | 572 to 118-129 ms | 383 to 129-143 ms |

The phone warmed from 36 to 41 C during the alternation, which slows both builds. The target of under 50 ms at 500
tracks is not met; the remaining cost is mostly CPU (`getSongFile` and the per-track conversion with a cold converter
cache), not filesystem access. With a cold converter cache (a queue restored after a restart) the `MediaItem` to `Track`
conversion alone is 70 to 130 ms at 1,000 tracks and is outside this change.

## 13. Explicit shuffle order: restore and offline cleanup (2026-11-28)

Validating 500-track queues on a Pixel 7 (temporary debug build, both limits at 500) found two defects that exist at
today's limit of 100 too.

### 13.1 The defects

1. **The shuffle order was lost on restore.** `restore()` turns Shuffle on while the timeline is empty and then appends the
   queue; Media3's `DefaultShuffleOrder.cloneAndInsert` puts every appended item at a random place. Only 2 of 499
   successors matched before and after a restart (1 of 99 at 100 tracks), the current track moved from play position 200 to
   398, and Previous no longer went back to what had been playing.
2. **Online to Offline with Shuffle on froze the main thread.** A shuffled queue could not be rebuilt (the re-inserted items
   would be shuffled again), so the cleanup removed one range at a time, each republishing the whole queue: about 22 ms per
   range at 500 tracks, 6.0 s (longest message 5.4 s) for an alternating downloaded/streamed queue.

### 13.2 The mechanism

The play order is now handed to the player as it is (`ShuffleOrderSupport.kt`):

- `PlaybackState` carries an optional `shuffleOrder` (queue positions in play order) and `shuffleOrderFingerprint` (64-bit
  FNV-1a of the queue's item ids in order). Both are additive: a state saved before them reads with both null and restores as
  it always did (a real old-format stream is a test fixture). A reshuffle with the same queue and index is a structural
  change, so it is written.
- An order is applied only if it is a complete permutation of the queue and its fingerprint is that of the queue the player
  holds, so an order recorded for another queue of the same length is refused. An order saved for a queue that was cut to
  the size limit is dropped.
- A restore applies the saved order once the queue has landed. The offline cleanup rebuilds a shuffled queue around the
  current item in four mutations (the same plan as without Shuffle) and gives the survivors' relative play order back.
- The controller's changes reach the service's player a moment after they were made (a device log showed "order of 500, queue
  of 0" when the order was handled right after the queue was added), so `PlaybackService` holds an order until the player's
  queue matches its fingerprint and applies it then (`PendingShuffleOrder`).

### 13.3 Result (Pixel 7)

| | before | after |
|---|---|---|
| Shuffled restore, 500 and 100 tracks, current at the start, middle and end of the order | 2/499 and 1/99 successors | identical order (499/499, 99/99) |
| Next, Previous, Repeat All wrap and 7 distant jumps after a restore | not meaningful (new order) | 0 wrong steps |
| Offline switch, Shuffle on, 500 tracks, alternating | 6.0 s, longest message 5.4 s | 285 ms, longest 160 ms (repeat: 268 ms, 130 ms) |
| Blocks of 2 / 4 / 12 | 3.1 s / 1.7 s / 654 ms | 283 / 244 / 256 ms |
| Same, Shuffle off | 240 ms, longest 120 ms | 260 ms, longest 131 ms |
| Same, 100 tracks, Shuffle on / off | not measured | 135 ms, 54 ms / 117 ms, 46 ms |

In every offline run the survivors were exactly the downloaded tracks plus the playing one, in the same relative play order,
and playback continued without errors. Android Auto (Desktop Head Unit): Next followed the shuffle order, the Shuffle button
kept a 500-item permutation, the longest message was 82 ms.

### 13.4 Remaining limitations

- **A held order is dropped after 3 s** (`PENDING_SHUFFLE_ORDER_TIMEOUT_MS`) if the queue it is for never reaches the player;
  the player then keeps the random order it made, as it did before this change. A newer shuffle event drops it as well.
- **Residual main-thread latency.** The offline cleanup still takes a single message of about 130 to 160 ms at 500 tracks
  (54 ms at 100), above the 50 ms budget, and the switch needs about 0.25 to 0.3 s end to end; the rest is the queue
  mutations, path building and the listeners. A cold start restores 500 tracks in 0.4 to 0.9 s with main-thread messages of
  67 to 111 ms (441 ms after a force-stop), mostly application start. Closing the service writes the state synchronously:
  63 to 66 ms at 500 tracks, accepted because that write is the durability backstop for the position.
- **One extra playlist publication** per applied order (three instead of two for a cleanup), about 3 ms of conversion at 250
  items.
- **Not tested:** long real-audio sessions at 500 tracks with the screen off (the longest run was 14 minutes of Next every
  2 s at 1,000 tracks, without an order), real network streaming at this size, Jukebox, an older app version reading a
  state written by this one, and the end of the Android Auto queue list on a real head unit (the Desktop Head Unit cannot
  scroll it).
- **A 64-bit fingerprint collision** between two different queues is possible in theory; the order must also be a valid
  permutation of the queue it is applied to.
- **The limit stays 100.** Raising it needs both `capQueueSize` and `normalizeQueue` (they share `MAX_QUEUE_SIZE`) and, on
  the evidence so far, the remaining items above.
