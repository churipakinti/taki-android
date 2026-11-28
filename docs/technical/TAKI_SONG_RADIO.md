# Song Radio: server-ranked similar songs (#14)

Validation record for Song Radio built on the server's `getSimilarSongs2` (2026-11-28). Endless Radio (#57), Artist
Radio and Daily Mix are separate and unchanged.

## 1. Behavior

"Start radio" on a song builds a finite queue of at most 30 songs (`TrackRadioQueueBuilder.TARGET_SIZE`), seed first:

1. **The server's similar songs** (`MusicService.getSimilarSongs`, OpenSubsonic `getSimilarSongs2`, asked for 50) in the
   order the server ranks them. On Navidrome a similarity plugin such as AudioMuse answers through the same call, so
   Taki has no AudioMuse setting, credential or detection: it uses whatever the server returns and never says that a
   plugin is active.
2. **Only if fewer than 29 usable songs came back** (nothing similar, an unsupported or refusing server, a sparse
   answer): the seed artist's top songs, the top songs of related artists, then songs of the seed's genre, in that order,
   after whatever similar songs there were.

There is no random filler. A radio that cannot find enough related songs is short ("Radio is shorter than usual"), and
with nothing but the seed it says there are not enough songs, as before.

## 2. Endpoint contract

| | |
|---|---|
| Request | `getSimilarSongs2.view?id=<song id>&count=50` (API 1.11.0, gated by `ApiVersionCheckWrapper`) |
| Response | `similarSongs2 -> song[]`; an empty list, an empty object, no key and a null all read as "nothing similar" |
| Id kind | The specification names an artist id. Navidrome hands the id to its similarity providers; on the validation server a **song id works** (also artist and album ids) |
| Count | Honored up to at least 500 on the validation server (no cap of 50) |
| Unknown id | `Api error: 70` (data not found), treated as "nothing similar" |
| Timing | About 400 to 500 ms per request |

Servers that refuse a song id or do not implement the call take the fallback path; nothing else changes for them.

## 3. Selection rules (`TrackRadioSelector`)

- The server's order is kept. Ranked songs have **no per-artist limit** (the server decided how related they are).
- Only a third song in a row by one artist waits, and is placed as soon as another artist's song has been placed.
- Duplicates, videos and further occurrences of the seed are dropped; the seed is first and appears once.
- Fallback songs keep the previous limits (at most 4 per artist, at most 2 in a row). Below 15 songs the limits are
  relaxed using only the candidates; nothing outside them is added.

## 4. Active server

The builder reads the active server before it starts and checks it after every request. If it changed, the result is
discarded by cancelling the coroutine (no toast, no queue change): the songs and the seed id belong to a server that is
no longer in use.

## 5. Validation

**Automated** (`:ultrasonic` 2,110 tests, `:core:subsonic-api` 305, 0 failures; the new ones are 21 in `:ultrasonic` and 7
in the API module): response parsing (all empty variants, order, parameters, the not-found error), the version gate, server
ranking, duplicates, videos, the seed, diversity, empty, unsupported, refused and sparse answers, every source failing,
server change at two points, cancellation passed on, and that no random songs are ever requested. Eight deliberate
breakages of the logic each failed at least one test.

**Pixel 7, Navidrome with AudioMuse** (a temporary debug build, scrobbling disabled):

- Three seeds: one request each; the queue was the seed plus server ranks 1 to 29 in exact order (no inversions), 30 songs,
  no random request, every song from the active server. It played, and Next advanced three times.
- The server's own answers had 32 to 36 distinct artists in 50 and at most 2 in a row, so the diversity rule did not
  change them.
- Empty, unsupported and refused answers (injected in front of the real server): a 17-song queue from the seed artist,
  related artists and genre, no random request, playable. A sparse answer (5 songs): those 5 first, then the fallbacks
  (22 songs).
- The active server switched to Offline one second into a four-second build: the radio was cancelled, nothing was queued,
  and the server setting was restored.
- The real action in the app (Album Detail, long-press a track, "Start radio"): one request, `similar=50 usable=50
  fallbackGroups=0 finalSize=30`, 30 songs playing from the seed.

**Comparison with Feishin: PASS.** For "Sur la tête" by Babylon Circus the nine recommendations visible in Feishin match
Taki's queue exactly and in the same order: Vida (Bunbury), Canela en Rama (El Kanka), Como estaba ahí Dios (Almafuerte),
Track 7 (Gyan Marcos & Shiva Bandits), Ayer también fue hoy (Pedro Pastor), La puerta abierta (Pedro Pastor feat.
Muerdo), Le Fils caché du pape (Babylon Circus), Mi sueño prohibido (Bunbury), Taking Pictures of You (The Kooks). Both
clients call the same endpoint, and Taki's only intentional changes (the seed first, at most 30 songs, duplicate and
consecutive-artist handling) did not change this seed's order. This does not establish which Navidrome plugin produced
the recommendations.

## 6. Not covered

- A real Navidrome without a similarity plugin (the fallback was exercised with injected answers in front of the real
  server, not with a second server).
- The artist limit and the consecutive-artist rule on real answers: they are unit-tested but did not trigger on the
  seeds tried.
- Servers other than Navidrome.

## 7. Acceptance criteria of #14

Song radio is built from the server's similar songs; unrelated library-wide random songs are never the fallback; Radio
and Shuffle remain different (radio uses `shuffle = false`); the queue avoids runs of one artist; sparse answers give a
shorter coherent queue; it does not depend on MusicBrainz or ISRC metadata; selection, fallback and diversity have
automated tests. Endless Radio (#57) stays a separate feature.
