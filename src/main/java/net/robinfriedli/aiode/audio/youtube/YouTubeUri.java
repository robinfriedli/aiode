package net.robinfriedli.aiode.audio.youtube;

import net.robinfriedli.aiode.exceptions.InvalidCommandException;
import org.apache.http.NameValuePair;
import org.apache.http.client.utils.URLEncodedUtils;

import javax.annotation.Nullable;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public record YouTubeUri(String id, boolean playlist) {

    private static final Pattern VIDEO_ID = Pattern.compile("[a-zA-Z0-9_-]{11}");
    private static final Pattern PLAYLIST_ID = Pattern.compile("[a-zA-Z0-9_-]+");
    private static final Pattern SHORT_PATH = Pattern.compile("/([a-zA-Z0-9_-]{11})/?");
    private static final Pattern VIDEO_PATH = Pattern.compile("/(?:shorts|live|embed|v)/([a-zA-Z0-9_-]{11})/?");

    /**
     * Parse a YouTube URL, returning null for URLs not belonging to YouTube.
     * When both a video and playlist ID are present, prefer the video unless explicitly requesting the playlist.
     */
    @Nullable
    public static YouTubeUri parseUrl(URI uri, boolean preferPlaylist) {
        String host = uri.getHost();
        if (host == null) {
            return null;
        }
        host = host.toLowerCase(Locale.ROOT);
        boolean shortUrl = host.equals("youtu.be");
        if (!shortUrl && !host.equals("youtube.com") && !host.endsWith(".youtube.com")) {
            return null;
        }

        String videoId = null;
        String playlistId = null;
        for (NameValuePair parameter : URLEncodedUtils.parse(uri, StandardCharsets.UTF_8)) {
            if (parameter.getName().equals("v")) {
                videoId = parameter.getValue();
            } else if (parameter.getName().equals("list")) {
                playlistId = parameter.getValue();
            }
        }

        Matcher pathMatcher = (shortUrl ? SHORT_PATH : VIDEO_PATH).matcher(uri.getPath());
        if (pathMatcher.matches()) {
            videoId = pathMatcher.group(1);
        }

        if (playlistId != null && (preferPlaylist || videoId == null)) {
            if (!PLAYLIST_ID.matcher(playlistId).matches()) {
                throw new InvalidCommandException("Invalid YouTube playlist ID");
            }
            return new YouTubeUri(playlistId, true);
        }
        if (videoId != null && VIDEO_ID.matcher(videoId).matches()) {
            return new YouTubeUri(videoId, false);
        }
        throw new InvalidCommandException("Expected a YouTube video or playlist URL");
    }
}
