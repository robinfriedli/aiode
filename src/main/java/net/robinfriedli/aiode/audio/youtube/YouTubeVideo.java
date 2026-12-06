package net.robinfriedli.aiode.audio.youtube;

import net.dv8tion.jda.api.entities.User;
import net.robinfriedli.aiode.audio.Playable;
import net.robinfriedli.aiode.audio.spotify.SpotifyTrack;
import net.robinfriedli.aiode.entities.*;
import net.robinfriedli.aiode.exceptions.UnavailableResourceException;
import net.robinfriedli.aiode.filebroker.FilebrokerPlayableWrapper;
import net.robinfriedli.filebroker.FilebrokerApi;
import org.hibernate.Session;

import javax.annotation.Nullable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Interface for all classes that may represent a YouTube video. Currently implemented by {@link YouTubeVideoImpl}
 * as the standard implementation for YouTube videos and {@link HollowYouTubeVideo} for YouTube videos that are loaded
 * asynchronously. This interface extends {@link Playable}, meaning it can be added to the queued and be played directly.
 */
public interface YouTubeVideo extends Playable {

    /**
     * Schedule a redirect only once for this playable instance.
     */
    boolean prepareFilebrokerRedirect();

    /**
     * Complete the redirect, including the no-match/cancellation case.
     */
    void completeFilebrokerRedirect(@Nullable FilebrokerPlayableWrapper post);

    boolean isRedirectedToFilebroker();

    /**
     * @return the id of the YouTube video, throwing an {@link UnavailableResourceException} if cancelled
     */
    String getVideoId() throws UnavailableResourceException;

    @Override
    default String getId() throws UnavailableResourceException {
        return getRedirectedSpotifyTrack() != null ? getRedirectedSpotifyTrack().getId() : getVideoId();
    }

    @Override
    default String getTitle() throws UnavailableResourceException {
        return getRedirectedSpotifyTrack() != null ? getRedirectedSpotifyTrack().getName() : getDisplay();
    }

    @Override
    default String getTitle(long timeOut, TimeUnit unit) throws UnavailableResourceException, TimeoutException {
        return getRedirectedSpotifyTrack() != null ? getRedirectedSpotifyTrack().getName() : getDisplay(timeOut, unit);
    }

    @Override
    default String getTitleNow(String alternativeValue) throws UnavailableResourceException {
        return getRedirectedSpotifyTrack() != null ? getRedirectedSpotifyTrack().getName() : getDisplayNow(alternativeValue);
    }

    @Override
    default String getPlaybackUrl() throws UnavailableResourceException {
        return String.format("https://www.youtube.com/watch?v=%s", getVideoId());
    }

    /**
     * @return the duration of the YouTube video in milliseconds or throw an {@link UnavailableResourceException} if cancelled
     */
    long getDuration() throws UnavailableResourceException;

    /**
     * @return the duration of the YouTube video in milliseconds or throw a {@link TimeoutException} if loading takes
     * longer that the provided amount of time
     */
    long getDuration(long timeOut, TimeUnit unit) throws UnavailableResourceException, TimeoutException;

    @Override
    default long getDurationMs() throws UnavailableResourceException {
        return getDuration();
    }

    @Override
    default long getDurationMs(long timeOut, TimeUnit unit) throws UnavailableResourceException, TimeoutException {
        return getDuration(timeOut, unit);
    }

    @Override
    default long getDurationNow(long alternativeValue) throws UnavailableResourceException {
        return getDuration();
    }

    @Nullable
    @Override
    default String getAlbumCoverUrl() {
        if (getRedirectedSpotifyTrack() != null) {
            return getRedirectedSpotifyTrack().getAlbumCoverUrl();
        }

        try {
            return String.format("https://img.youtube.com/vi/%s/maxresdefault.jpg", getVideoId());
        } catch (UnavailableResourceException e) {
            return null;
        }
    }

    @Override
    default PlaylistItem export(Playlist playlist, User user, Session session) {
        if (getRedirectedSpotifyTrack() != null) {
            return getRedirectedSpotifyTrack().exhaustiveMatch(
                track -> new Song(track, user, playlist, session),
                episode -> new Episode(episode, user, playlist)
            );
        }
        return new Video(this, user, playlist, session);
    }

    @Override
    default Source getSource() {
        return getRedirectedSpotifyTrack() != null ? Source.SPOTIFY : Source.YOUTUBE;
    }

    /**
     * @return the associated Spotify track, if present (including legacy persisted YouTube redirects).
     */
    @Nullable
    default SpotifyTrack getRedirectedSpotifyTrack() {
        return null;
    }

    void resolveFilebrokerRedirect(Session session, FilebrokerApi filebrokerApi);

    void cancelPendingFilebrokerRedirect();
}
