# Queue scalability benchmark

Measures what a large playback queue costs on a real device, and which layer the cost comes from.
It exists to give the work on Taki's 100-track queue limit (`MAX_QUEUE_SIZE`) numbers instead of
assumptions.

This module is test-only. It has no main sources, no other module depends on it, and nothing in
it can reach a debug or release build of the app. The instrumentation APK has its own package
(`io.github.churipakinti.taki.queuebench.test`); it creates a private ExoPlayer and Media3 session
and never talks to an installed Taki build or reads its data.

## Running it

Install and run by hand, so nothing else on the device is installed or removed:

```bash
./gradlew :queue-benchmark:assembleDebugAndroidTest
```

```bash
adb install -r -t queue-benchmark/build/outputs/apk/androidTest/debug/queue-benchmark-debug-androidTest.apk
```

```bash
adb shell am instrument -w -e sizes 100,500,5000,10000 io.github.churipakinti.taki.queuebench.test/androidx.test.runner.AndroidJUnitRunner
```

```bash
adb uninstall io.github.churipakinti.taki.queuebench.test
```

A full run takes several minutes. Optional arguments: `-e configs BARE,SESSION` to run a subset,
`-e budgetMs 20000` to change the time budget of the individual-removal loop.

## Reading the output

One line per measurement, also written to logcat under the tag `QUEUEBENCH`:

```
QB|n|config|payload|op|call_ms|settle_ms|ops|timeline_events|legacy_queue_callbacks|note
```

- `call_ms`: how long the operation blocked the main thread in one turn. This is the number that
  matters for an ANR (the system gives up on an app after about 5,000 ms).
- `settle_ms`: from the start of the operation until the main looper is idle again and the player
  has reached the expected state.
- `ops`: how many mutations the operation made.
- `timeline_events`: `onTimelineChanged` callbacks on the ExoPlayer.
- `legacy_queue_callbacks`: full-queue updates received by a platform `MediaController`, the
  interface Android Auto and Bluetooth use.

### Configurations

| Config | What is attached | What it isolates |
|---|---|---|
| `BARE` | ExoPlayer only | The playback engine |
| `SESSION_NO_TIMELINE` | Session whose player hides `COMMAND_GET_TIMELINE` | Session overhead with no queue sync |
| `SESSION` | Session, no controller | Adds the queue publication to the platform session |
| `SESSION_LEGACY_OBSERVER` | Session + platform `MediaController` callback | Adds a legacy observer, and shows what it receives |
| `SESSION_CONTROLLER` | Session + in-process Media3 `MediaController` issuing the mutations | The path Taki's `MediaPlayerManager` uses |

`SESSION` minus `SESSION_NO_TIMELINE` is the cost of publishing the queue. `SESSION_NO_TIMELINE`
minus `BARE` is the rest of the session.

`HEAVY` items carry the extras `Track.toMediaItem()` attaches today; `LIGHT` items carry title,
artist and album only.

### Operations

| Operation | What it does |
|---|---|
| `build_single` | One `setMediaItems()` with the whole queue |
| `build_chunked_200` | `addMediaItems()` in chunks of 200, as `addToPlaylistLocked()` does |
| `prepare_to_ready`, `seek_to_last_ready` | Prepare the current item; jump to the last item |
| `remove_all_but_current_ranges` | Two `removeMediaItems()` calls |
| `remove_all_but_current_individually` | One `removeMediaItem()` per item, as `removeIncompleteTracksFromPlaylist()` does |
| `keep_every_other_in_4_mutations` | Scattered keep-set: drop both sides of the current item, re-add the survivors |
| `legacy_queue_fetch` | Size and parcel size of the queue a legacy controller is handed |
| `heap_delta_kb` | Java heap growth from before the items exist to after the queue is built (rough) |
| `PERSISTENCE` rows | Java-serializing the real `Track` class through `AtomicFile`, as the app does |

Above 1,000 items the individual-removal loop is capped at 300 removals in turns of 20: issued in
one turn against 5,000 items it exhausts the heap, and through a controller it keeps the session
busy for minutes. Compare those rows by cost per removal (`call_ms / ops`).

## Limits

- Synthetic items and a one-second silent WAV; no network, no Taki data source, no Taki listeners.
  The app's own per-change work (playlist publish, persistence) is not in these numbers.
- No input events are dispatched, so the system never raises a real ANR here. A `call_ms` above
  5,000 is the proxy.
- The legacy observer is a platform `MediaController` inside the test process, not Android Auto
  itself.
- One device, one run per row. Treat differences below roughly 20% as noise.

The deterministic counterpart (how many timeline changes each removal strategy produces, and what
the limit does today) is `QueueScalabilityCharacterizationTest` in `:ultrasonic`.

Results of the runs made so far are summarised in
[docs/technical/TAKI_QUEUE_SCALABILITY.md](../docs/technical/TAKI_QUEUE_SCALABILITY.md). Raw output
kept under `results/` is local and not tracked.
