package net.robinfriedli.aiode.audio.spotify;

import net.robinfriedli.aiode.audio.UrlPlayable;
import net.robinfriedli.aiode.audio.spotify.SpotifyTrackRedirect.ResolvedPlayables;
import net.robinfriedli.aiode.audio.youtube.HollowYouTubeVideo;
import net.robinfriedli.aiode.audio.youtube.YouTubeVideoImpl;
import net.robinfriedli.aiode.entities.UrlTrack;
import net.robinfriedli.aiode.exceptions.UnavailableResourceException;
import org.testng.annotations.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.testng.Assert.*;

public class SpotifyTrackRedirectTest {

    private static final String SOUNDCLOUD_URL = "https://soundcloud.com/example/track";

    @Test
    public void resultBecomesVisibleOnlyWhenPublished() throws Exception {
        SpotifyTrackRedirect redirect = new SpotifyTrackRedirect(null);
        YouTubeVideoImpl youtube = youtube();
        UrlPlayable fallback = soundCloud();
        assertFalse(redirect.isDone());
        assertEquals(redirect.getDurationNow(-1), -1L);
        assertTrue(redirect.complete(new ResolvedPlayables(null, youtube, fallback)));
        assertTrue(redirect.isDone());
        assertEquals(redirect.getDurationNow(-1), 1234L);
        assertEquals(redirect.getPlaybackUrl(), "https://www.youtube.com/watch?v=test-video");
        assertSame(redirect.getCompletedSoundCloudTrack(), fallback);
        assertTrue(redirect.isYouTube());
    }

    @Test
    public void unavailableYoutubeDoesNotHideSoundCloud() throws UnavailableResourceException {
        SpotifyTrackRedirect redirect = new SpotifyTrackRedirect(null);
        assertTrue(redirect.complete(new ResolvedPlayables(null, null, soundCloud())));
        assertEquals(redirect.getPlaybackUrl(), SOUNDCLOUD_URL);
        assertFalse(redirect.isYouTube());
    }

    @Test
    public void noMatchCompletesWithoutPretendingToBeYoutube() {
        SpotifyTrackRedirect redirect = new SpotifyTrackRedirect(null);
        assertTrue(redirect.complete(ResolvedPlayables.EMPTY));
        assertTrue(redirect.isDone());
        assertFalse(redirect.isCanceled());
        assertFalse(redirect.isYouTube());
        expectThrows(UnavailableResourceException.class, redirect::getPlaybackUrl);
    }

    @Test
    public void cancellationWinsAgainstLatePublication() {
        SpotifyTrackRedirect redirect = new SpotifyTrackRedirect(null);
        redirect.cancel();
        assertFalse(redirect.complete(new ResolvedPlayables(null, youtube(), soundCloud())));
        assertTrue(redirect.isDone());
        assertTrue(redirect.isCanceled());
        assertNull(redirect.getCompletedFilebrokerPost());
        assertNull(redirect.getCompletedSoundCloudTrack());
        expectThrows(UnavailableResourceException.class, redirect::getPlaybackUrl);
    }

    @Test
    public void lateCancellationCannotDiscardCompletedResult() throws Exception {
        SpotifyTrackRedirect redirect = new SpotifyTrackRedirect(null);
        assertTrue(redirect.complete(new ResolvedPlayables(null, youtube(), null)));
        redirect.cancel();
        assertFalse(redirect.isCanceled());
        assertFalse(redirect.complete(ResolvedPlayables.EMPTY));
        assertEquals(redirect.getPlaybackUrl(), "https://www.youtube.com/watch?v=test-video");
    }

    @Test
    public void timedGetterDoesNotWaitForResolverMonitor() throws Exception {
        SpotifyTrackRedirect redirect = new SpotifyTrackRedirect(null);
        CountDownLatch finished = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            synchronized (redirect) {
                var task = executor.submit(() -> {
                    try {
                        expectThrows(TimeoutException.class, () -> redirect.getDurationMs(10, TimeUnit.MILLISECONDS));
                    } finally {
                        finished.countDown();
                    }
                });
                assertTrue(finished.await(5, TimeUnit.SECONDS));
                task.get(5, TimeUnit.SECONDS);
            }
        } finally {
            redirect.cancel();
        }
    }

    @Test
    public void hollowPlaylistItemCanStillBePopulatedIndependently() throws Exception {
        HollowYouTubeVideo video = new HollowYouTubeVideo();
        assertTrue(video.isHollow());
        assertFalse(video.isDone());
        assertNull(video.getRedirectedSpotifyTrack());
        video.setId("test-video");
        video.setTitle("Track");
        video.setDuration(1234L);
        assertTrue(video.isDone());
        assertEquals(video.getPlaybackUrl(), "https://www.youtube.com/watch?v=test-video");
        assertEquals(video.getDuration(), 1234L);
    }

    private static YouTubeVideoImpl youtube() {
        return new YouTubeVideoImpl("Track", "test-video", 1234L);
    }

    private static UrlPlayable soundCloud() {
        UrlTrack track = new UrlTrack();
        track.setUrl(SOUNDCLOUD_URL);
        track.setTitle("Track");
        track.setDuration(1234L);
        return new UrlPlayable(track);
    }
}
