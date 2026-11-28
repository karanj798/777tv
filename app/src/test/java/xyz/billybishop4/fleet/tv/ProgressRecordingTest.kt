package xyz.billybishop4.fleet.tv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Karan's rule (2026-11-28): content played from the portal VOD tab
 * must not be added to Continue Watching. Continue Watching and
 * resume share the one stored-progress store, so the gate is the
 * recording decision itself — [Watch.recordsProgress], the predicate
 * FleetModel.saveProgress applies. The fixtures mirror the three
 * real Watch shapes the app builds; nothing here contacts a portal.
 */
class ProgressRecordingTest {
    private val provider = Provider(id = "p1", name = "Fixture Portal", url = "http://portal.example/", mac = "00:00:00:00:00:00")

    @Test fun portalVodMovieRecordsNoProgress() {
        // The shape StalkerClient.vodWatch builds: provider set, no
        // channel, not live, provider-scoped title id.
        val watch = Watch(Title("${provider.id}:42", "Fixture Movie", "movie"), Stream("Fixture Movie", "http://cdn.example/m.mpg"),
            live = false, provider = provider)
        assertFalse(watch.recordsProgress())
    }

    @Test fun portalVodEpisodeRecordsNoProgress() {
        // vodWatch encodes the episode in the provider-scoped title id
        // and leaves Watch.episode null — mirrored exactly here.
        val watch = Watch(Title("${provider.id}:42:3", "Fixture Show", "series"), Stream("Fixture Show", "http://cdn.example/e.mpg"),
            live = false, provider = provider)
        assertFalse(watch.recordsProgress())
    }

    @Test fun onDemandWatchStillRecordsProgress() {
        // The shape NativeBrowse builds for Stremio plays: no provider.
        val watch = Watch(Title("tt0000001", "Fixture On-Demand", "movie"), Stream("Fixture On-Demand", "http://cdn.example/od.mpg"))
        assertTrue(watch.recordsProgress())
    }

    @Test fun liveWatchRecordsNoProgressAsBefore() {
        val channel = Channel("9", "Fixture Nine", "", command = "ffmpeg http://cdn.example/9.mpg")
        val watch = Watch(Title(channel.id, channel.name, "channel"), Stream(channel.name, "http://cdn.example/9.mpg"),
            live = true, provider = provider, channel = channel)
        assertFalse(watch.recordsProgress())
    }
}
