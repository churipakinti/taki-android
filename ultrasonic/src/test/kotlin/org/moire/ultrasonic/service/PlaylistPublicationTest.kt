/*
 * PlaylistPublicationTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import io.reactivex.rxjava3.disposables.Disposable
import java.util.Collections
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.moire.ultrasonic.domain.Track
import org.moire.ultrasonic.service.MediaPlayerManager.InsertionMode
import org.moire.ultrasonic.util.MediaItemConverter
import org.moire.ultrasonic.util.buildMediaItem
import org.moire.ultrasonic.util.setRating
import org.moire.ultrasonic.util.setStarred
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Change 2a - the queue is published (which converts every item) when the queue changes, not when the
 * player only learns more about the items it already has.
 *
 * Media3 reports a timeline change as PLAYLIST_CHANGED for add, remove, move and replace, and as
 * SOURCE_UPDATE when only item data such as a duration changes. A [FakeMedia3Player] reports both, and the
 * manager's real timeline listener runs against it. A publication is observed on
 * [RxBus.playlistPublisher]; whether items were converted is observed through the converter cache, which
 * only fills when `toTrack()` has to convert.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
class PlaylistPublicationTest {

    private lateinit var serializer: PlaybackStateSerializer
    private lateinit var manager: MediaPlayerManager
    private lateinit var player: FakeMedia3Player
    private lateinit var subscription: Disposable

    private val published: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())
    private val reasons: MutableList<Int> = mutableListOf()

    // The converter cache holds its entries weakly; keep the seeded items alive for the whole test.
    private val seededItems = mutableListOf<MediaItem>()

    @Before
    fun setUp() {
        RobolectricUAppContext.install()
        clearCaches()
        serializer = mock()
        manager = MediaPlayerManager(serializer, mock())
        player = newPlayer()
        manager.setPrivateField("controller", player)
        subscription = RxBus.playlistPublisher.subscribe { tracks -> published.add(tracks.map { it.id }) }
    }

    @After
    fun tearDown() {
        subscription.dispose()
        clearCaches()
        seededItems.clear()
    }

    private fun newPlayer(): FakeMedia3Player = FakeMedia3Player(Looper.getMainLooper()).also { listenTo(it) }

    private fun listenTo(fake: FakeMedia3Player) {
        fake.addListener(manager.getPrivateField("listeners") as Player.Listener)
        fake.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                reasons += reason
            }
        })
    }

    // --- A source update leaves the queue alone ----------------------------------------------------

    @Test
    fun `a duration-only change is reported as a source update`() {
        load("a", 5)
        reasons.clear()

        player.updateDurations(123_000_000L)
        idle()

        assertEquals(listOf(Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE), reasons)
    }

    @Test
    fun `a source update is not published and converts nothing`() {
        load("a", 50)
        assertEquals("the queue was published once when it was loaded", 1, published.size)
        clearCaches()

        repeat(5) { round ->
            player.updateDurations(100_000_000L + round)
            idle()
        }

        assertEquals("no further publication", 1, published.size)
        assertEquals("no item was converted", 0, MediaItemConverter.trackCache.size)
    }

    @Test
    fun `a source update after a structural change is judged against the new queue`() {
        load("a", 10)
        player.addMediaItems(items("b", 5))
        idle()
        assertEquals("loaded, then extended", 2, published.size)
        assertEquals(15, published.last().size)

        player.updateDurations(111_000_000L)
        idle()
        assertEquals("the extended queue is the published one: nothing to do", 2, published.size)

        player.removeMediaItems(0, 3)
        idle()
        assertEquals(3, published.size)
        assertEquals(12, published.last().size)

        player.updateDurations(222_000_000L)
        idle()
        assertEquals(3, published.size)
    }

    // --- Structural changes are published ----------------------------------------------------------------

    @Test
    fun `adding tracks publishes the new queue`() {
        load("a", 5)

        player.addMediaItems(items("b", 3))
        idle()

        assertEquals(2, published.size)
        assertEquals(ids("a", 5) + ids("b", 3), published.last())
    }

    @Test
    fun `removing tracks publishes the remaining queue`() {
        load("a", 6)

        player.removeMediaItems(1, 3)
        idle()

        assertEquals(2, published.size)
        assertEquals(listOf("a0", "a3", "a4", "a5"), published.last())
    }

    @Test
    fun `moving a track publishes the new order even though the size is the same`() {
        load("a", 5)

        player.moveMediaItem(0, 4)
        idle()

        assertEquals(2, published.size)
        assertEquals(listOf("a1", "a2", "a3", "a4", "a0"), published.last())
    }

    @Test
    fun `clearing the queue publishes an empty queue`() {
        load("a", 5)

        player.clearMediaItems()
        idle()

        assertEquals(2, published.size)
        assertEquals(emptyList<String>(), published.last())
    }

    @Test
    fun `replacing the queue with another one of the same size publishes it`() {
        load("a", 5)

        player.setMediaItems(items("z", 5), 0, 0L)
        idle()

        assertEquals(2, published.size)
        assertEquals(ids("z", 5), published.last())
    }

    @Test
    fun `a bulk change publishes once, when it ends`() {
        load("a", 3)
        published.clear()

        runBlocking {
            manager.withTimelinePublishSuppressed {
                player.addMediaItems(items("b", 4))
                idle()
                player.addMediaItems(items("c", 4))
                idle()
                assertEquals("nothing is published while the change is in progress", 0, published.size)
            }
        }

        assertEquals(1, published.size)
        assertEquals(ids("a", 3) + ids("b", 4) + ids("c", 4), published.last())
    }

    @Test
    fun `a start that is waiting for the shuffle order still runs on a source update`() {
        load("a", 5)
        var ran = false
        manager.setPrivateField("deferredPlay", { ran = true } as () -> Unit)

        player.updateDurations(99_000_000L)
        idle()

        assertTrue("the deferred start ran", ran)
        assertNull("and was cleared", manager.getPrivateField("deferredPlay"))
        assertEquals("the source update itself was still not published", 1, published.size)
    }

    // --- Restoration and controller reconstruction ---------------------------------------------------

    @Test
    fun `a restored queue is published when it lands and later source updates are skipped`() {
        val tracks = tracks("r", 20)
        val state = PlaybackState(
            songs = tracks,
            currentPlayingIndex = 7,
            currentPlayingPosition = 5_000,
            shufflePlay = false,
            repeatMode = Player.REPEAT_MODE_OFF
        )

        manager.restore(state, autoPlay = false)
        pumpUntil { player.mediaItemCount == 20 && player.currentMediaItemIndex == 7 }

        assertTrue("published when it landed", published.isNotEmpty())
        assertEquals(tracks.map { it.id }, published.last())
        val count = published.size

        player.updateDurations(77_000_000L)
        idle()

        assertEquals(count, published.size)
    }

    @Test
    fun `after the controller is replaced the same queue is not republished by a source update`() {
        load("a", 8)
        // A new controller starts with the queue already in place: no timeline change is reported for it.
        val replacement = FakeMedia3Player(Looper.getMainLooper())
        replacement.setMediaItems(items("a", 8), 0, 0L)
        idle()
        listenTo(replacement)
        manager.setPrivateField("controller", replacement)
        published.clear()
        reasons.clear()

        replacement.updateDurations(55_000_000L)
        idle()

        assertTrue("a source update happened", Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE in reasons)
        assertEquals("the queue it holds is the one that was published", 0, published.size)
    }

    @Test
    fun `after the controller is replaced a different queue is published even on a source update`() {
        load("a", 8)
        val replacement = FakeMedia3Player(Looper.getMainLooper())
        replacement.setMediaItems(items("other", 8), 0, 0L)
        idle()
        listenTo(replacement)
        manager.setPrivateField("controller", replacement)
        published.clear()

        replacement.updateDurations(55_000_000L)
        idle()

        assertEquals(1, published.size)
        assertEquals(ids("other", 8), published.last())
    }

    // --- Heart and rating ---------------------------------------------------------------------------------

    @Test
    fun `a heart from the notification path reaches the saved queue although source updates are not published`() {
        load("a", 6)
        player.seekTo(2, 0L)
        idle()
        val current = player.currentMediaItem!!
        published.clear()

        // The notification and Android Auto patch the item directly; nothing is published for it.
        current.setStarred(true)
        player.updateDurations(66_000_000L)
        idle()
        assertEquals("a source update is still not published", 0, published.size)

        saveSession()

        val saved = savedTracks()
        assertEquals(6, saved.size)
        assertTrue("the liked track is saved as liked", saved.first { it.id == "a2" }.starred)
        assertFalse(saved.first { it.id == "a3" }.starred)
    }

    @Test
    fun `a star rating written to an item reaches the saved queue`() {
        load("a", 4)
        player.seekTo(1, 0L)
        idle()

        player.currentMediaItem!!.setRating(4)
        player.updateDurations(44_000_000L)
        idle()
        saveSession()

        assertEquals(4, savedTracks().first { it.id == "a1" }.userRating)
    }

    @Test
    fun `the saved queue follows the player, not what was last published`() {
        load("a", 5)
        player.addMediaItems(items("b", 2))
        idle()
        player.updateDurations(33_000_000L)
        idle()

        saveSession()

        assertEquals(ids("a", 5) + ids("b", 2), savedTracks().map { it.id })
    }

    // --- The decision itself --------------------------------------------------------------------------------

    @Test
    fun `only a source update that matches the published queue is redundant`() {
        val timeline = timelineOf("a", 4)
        val same = tracks("a", 4)
        val source = Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE
        val changed = Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED

        assertTrue(isRedundantSourceUpdate(timeline, source, same))
        assertFalse("a playlist change is always published", isRedundantSourceUpdate(timeline, changed, same))
        assertFalse("nothing was published yet", isRedundantSourceUpdate(timeline, source, null))
        assertFalse("a different size", isRedundantSourceUpdate(timeline, source, tracks("a", 3)))
        assertFalse(
            "the same size is not enough: another id",
            isRedundantSourceUpdate(timeline, source, tracks("a", 3) + tracks("x", 1))
        )
        assertFalse(
            "the same ids in another order",
            isRedundantSourceUpdate(timeline, source, same.reversed())
        )
        assertFalse(
            "one id in the middle differs",
            isRedundantSourceUpdate(timeline, source, same.toMutableList().also { it[2] = track("q") })
        )
    }

    @Test
    fun `an empty queue that was published as empty is redundant on a source update`() {
        val empty = timelineOf("a", 0)

        assertTrue(isRedundantSourceUpdate(empty, Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE, emptyList()))
        assertFalse(isRedundantSourceUpdate(empty, Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE, tracks("a", 1)))
    }

    // --- Helpers ----------------------------------------------------------------------------------------------

    private fun ids(prefix: String, count: Int) = List(count) { "$prefix$it" }

    private fun track(id: String) = Track(id = id, title = "Song $id", artist = "Artist", isDirectory = false)

    /** Tracks whose items are seeded into the converter cache, so adding them never reaches Storage. */
    private fun tracks(prefix: String, count: Int): List<Track> = ids(prefix, count).map { id ->
        track(id).also { t ->
            val item = item(id)
            seededItems += item
            MediaItemConverter.addToCache(t.id, item)
        }
    }

    private fun item(id: String): MediaItem {
        val item = buildMediaItem(title = "Song $id", mediaId = id, isPlayable = true, artist = "Artist")
        item.mediaMetadata.extras!!.putBoolean("starred", false)
        return item
    }

    private fun items(prefix: String, count: Int): List<MediaItem> = ids(prefix, count).map { item(it) }

    /** Loads a queue into the player, lets the manager see the timeline change and forgets what that published. */
    private fun load(prefix: String, count: Int) {
        player.setMediaItems(items(prefix, count), 0, 0L)
        idle()
    }

    private fun timelineOf(prefix: String, count: Int): Timeline {
        val fake = FakeMedia3Player(Looper.getMainLooper())
        if (count > 0) fake.setMediaItems(items(prefix, count), 0, 0L)
        idle()
        return fake.currentTimeline
    }

    private fun saveSession() {
        val method = MediaPlayerManager::class.java.getDeclaredMethod("serializeCurrentSession")
            .apply { isAccessible = true }
        method.invoke(manager)
    }

    private fun savedTracks(): List<Track> {
        val songs = argumentCaptor<Iterable<Track>>()
        verify(serializer).serializeAsync(songs.capture(), any(), any(), any(), any(), anyOrNull(), anyOrNull())
        return songs.firstValue.toList()
    }

    private fun clearCaches() {
        MediaItemConverter.mediaItemCache.clear()
        MediaItemConverter.trackCache.clear()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun pumpUntil(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            idle()
            if (condition()) return
            Thread.sleep(5)
        }
        idle()
    }
}
