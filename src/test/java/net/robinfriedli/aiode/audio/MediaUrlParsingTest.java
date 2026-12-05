package net.robinfriedli.aiode.audio;

import net.robinfriedli.aiode.audio.spotify.SpotifyUri;
import net.robinfriedli.aiode.audio.youtube.YouTubeUri;
import net.robinfriedli.aiode.exceptions.InvalidCommandException;
import org.testng.annotations.Test;

import java.net.URI;
import java.util.Locale;

import static org.testng.Assert.*;

public class MediaUrlParsingTest {

    private static final String SPOTIFY_ID = "697M5JB8FDIyRXEXgl1pBZ";
    private static final String YOUTUBE_ID = "kXYiU_JCYtU";
    private static final String PLAYLIST_ID = "PL_example";

    @Test
    public void parseSpotifyUrls() {
        for (SpotifyUri.Type type : SpotifyUri.Type.values()) {
            String path = type.name().toLowerCase(Locale.ROOT) + "/" + SPOTIFY_ID;
            SpotifyUri uri = SpotifyUri.parseUrl(URI.create("https://open.spotify.com/intl-de/" + path + "?si=example"));
            assertNotNull(uri);
            assertEquals(uri.getId(), SPOTIFY_ID);
            assertEquals(uri.getType(), type);
        }
    }

    @Test
    public void parseYouTubeUrls() {
        YouTubeUri expected = new YouTubeUri(YOUTUBE_ID, false);
        assertEquals(YouTubeUri.parseUrl(URI.create("https://www.youtube.com/watch?v=" + YOUTUBE_ID), false), expected);
        assertEquals(YouTubeUri.parseUrl(URI.create("https://youtu.be/" + YOUTUBE_ID + "?si=example"), false), expected);
        assertEquals(YouTubeUri.parseUrl(URI.create("https://www.youtube.com/shorts/" + YOUTUBE_ID), false), expected);
        assertEquals(YouTubeUri.parseUrl(URI.create("https://www.youtube.com/live/" + YOUTUBE_ID), false), expected);
        assertEquals(
            YouTubeUri.parseUrl(URI.create("https://www.youtube.com/playlist?list=" + PLAYLIST_ID), false),
            new YouTubeUri(PLAYLIST_ID, true)
        );
    }

    @Test
    public void selectPlaylistFromVideoUrl() {
        URI uri = URI.create("https://www.youtube.com/watch?v=" + YOUTUBE_ID + "&list=" + PLAYLIST_ID);
        assertEquals(YouTubeUri.parseUrl(uri, false), new YouTubeUri(YOUTUBE_ID, false));
        assertEquals(YouTubeUri.parseUrl(uri, true), new YouTubeUri(PLAYLIST_ID, true));
    }

    @Test
    public void rejectUnrelatedHosts() {
        assertNull(YouTubeUri.parseUrl(URI.create("https://youtube.com.example.org/watch?v=" + YOUTUBE_ID), false));
        assertNull(SpotifyUri.parseUrl(URI.create("https://open.spotify.com.example.org/track/" + SPOTIFY_ID)));
    }

    @Test(expectedExceptions = InvalidCommandException.class)
    public void rejectMalformedSpotifyUrl() {
        SpotifyUri.parseUrl(URI.create("https://open.spotify.com/track/invalid"));
    }

    @Test(expectedExceptions = InvalidCommandException.class)
    public void rejectMalformedYouTubeUrl() {
        YouTubeUri.parseUrl(URI.create("https://www.youtube.com/watch?v=invalid"), false);
    }
}
