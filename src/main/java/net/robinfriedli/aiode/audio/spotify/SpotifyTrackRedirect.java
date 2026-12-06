package net.robinfriedli.aiode.audio.spotify;

import com.google.common.base.Strings;
import net.dv8tion.jda.api.entities.User;
import net.robinfriedli.aiode.Aiode;
import net.robinfriedli.aiode.audio.AbstractSoftCachedPlayable;
import net.robinfriedli.aiode.audio.Playable;
import net.robinfriedli.aiode.audio.UrlPlayable;
import net.robinfriedli.aiode.audio.youtube.YouTubeVideo;
import net.robinfriedli.aiode.concurrent.EagerFetchQueue;
import net.robinfriedli.aiode.entities.Episode;
import net.robinfriedli.aiode.entities.Playlist;
import net.robinfriedli.aiode.entities.PlaylistItem;
import net.robinfriedli.aiode.entities.Song;
import net.robinfriedli.aiode.exceptions.CommandRuntimeException;
import net.robinfriedli.aiode.exceptions.UnavailableResourceException;
import net.robinfriedli.aiode.filebroker.FilebrokerPlayableWrapper;
import net.robinfriedli.aiode.function.CheckedConsumer;
import net.robinfriedli.aiode.persist.StaticSessionProvider;
import org.hibernate.Session;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public class SpotifyTrackRedirect extends AbstractSoftCachedPlayable {

    private final SpotifyTrack spotifyTrack;

    private final CompletableFuture<ResolvedPlayables> resolution = new CompletableFuture<>();
    private final AtomicBoolean loading = new AtomicBoolean();

    public SpotifyTrackRedirect(SpotifyTrack spotifyTrack) {
        this.spotifyTrack = spotifyTrack;
    }

    public SpotifyTrack getSpotifyTrack() {
        return spotifyTrack;
    }

    public boolean isDone() {
        return resolution.isDone();
    }

    public boolean isCanceled() {
        return resolution.isCancelled();
    }

    public boolean isYouTube() {
        return getResolution().primary() instanceof YouTubeVideo;
    }

    public void cancel() {
        resolution.cancel(false);
    }

    public boolean isRedirectedToFilebroker() {
        ResolvedPlayables playables = getResolutionNow();
        return playables != null && playables.filebrokerPost() != null;
    }

    // Completion and cancellation compete atomically. Only the winner may publish a result.
    boolean complete(ResolvedPlayables playables) {
        return resolution.complete(playables);
    }

    void markLoading() {
        loading.set(true);
    }

    private ResolvedPlayables getResolution() {
        try {
            try {
                return getResolution(100, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                fetch();
                return getResolution(3, TimeUnit.MINUTES);
            }
        } catch (TimeoutException e) {
            throw new RuntimeException("Loading timed out", e);
        }
    }

    private ResolvedPlayables getResolution(long timeout, TimeUnit unit) throws TimeoutException {
        try {
            return resolution.get(timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } catch (ExecutionException e) {
            throw new RuntimeException(e);
        } catch (CancellationException e) {
            return ResolvedPlayables.EMPTY;
        }
    }

    @Nullable
    private ResolvedPlayables getResolutionNow() {
        try {
            return resolution.getNow(null);
        } catch (CancellationException e) {
            return ResolvedPlayables.EMPTY;
        }
    }

    @Nullable
    public FilebrokerPlayableWrapper getCompletedFilebrokerPost() {
        return getResolution().filebrokerPost();
    }

    @Nullable
    public UrlPlayable getCompletedSoundCloudTrack() {
        return getResolution().soundCloudTrack();
    }

    record ResolvedPlayables(
        @Nullable FilebrokerPlayableWrapper filebrokerPost,
        @Nullable YouTubeVideo youTubeVideo,
        @Nullable UrlPlayable soundCloudTrack
    ) {
        static final ResolvedPlayables EMPTY = new ResolvedPlayables(null, null, null);

        @Nullable
        Playable primary() {
            if (filebrokerPost != null) {
                return filebrokerPost;
            }
            return youTubeVideo != null ? youTubeVideo : soundCloudTrack;
        }

        Playable requirePrimary() throws UnavailableResourceException {
            Playable playable = primary();
            if (playable == null) {
                throw new UnavailableResourceException();
            }
            return playable;
        }

        boolean isEmpty() {
            return filebrokerPost == null
                && youTubeVideo == null
                && soundCloudTrack == null;
        }
    }

    private Playable getPrimary() throws UnavailableResourceException {
        return getResolution().requirePrimary();
    }

    private Playable getPrimary(long timeout, TimeUnit unit) throws TimeoutException, UnavailableResourceException {
        return getResolution(timeout, unit).requirePrimary();
    }

    @Nullable
    private Playable getPrimaryNow() throws UnavailableResourceException {
        ResolvedPlayables playables = getResolutionNow();
        return playables == null ? null : playables.requirePrimary();
    }

    @Override
    public String getPlaybackUrl() throws UnavailableResourceException {
        return getPrimary().getPlaybackUrl();
    }

    @Override
    public String getId() throws UnavailableResourceException {
        return spotifyTrack.getId();
    }

    @Override
    public String getTitle() throws UnavailableResourceException {
        String name = spotifyTrack.getName();
        if (!Strings.isNullOrEmpty(name)) {
            return name;
        } else {
            return getPrimary().getTitle();
        }
    }

    @Override
    public String getTitle(long timeOut, TimeUnit unit) throws UnavailableResourceException, TimeoutException {
        if (!Strings.isNullOrEmpty(spotifyTrack.getName())) {
            return spotifyTrack.getName();
        }
        return getPrimary(timeOut, unit).getTitle();
    }

    @Override
    public String getTitleNow(String alternativeValue) throws UnavailableResourceException {
        if (!Strings.isNullOrEmpty(spotifyTrack.getName())) {
            return spotifyTrack.getName();
        }
        Playable primary = getPrimaryNow();
        return primary != null ? primary.getTitle() : alternativeValue;
    }

    @Override
    public String getDisplay() throws UnavailableResourceException {
        String display = spotifyTrack.getDisplay();
        if (!Strings.isNullOrEmpty(display)) {
            return display;
        }
        return getPrimary().getDisplay();
    }

    @Override
    public String getDisplay(long timeOut, TimeUnit unit) throws UnavailableResourceException, TimeoutException {
        String display = spotifyTrack.getDisplay();
        if (!Strings.isNullOrEmpty(display)) {
            return display;
        }
        return getPrimary(timeOut, unit).getDisplay();
    }

    @Override
    public String getDisplayNow(String alternativeValue) throws UnavailableResourceException {
        String display = spotifyTrack.getDisplay();
        if (!Strings.isNullOrEmpty(display)) {
            return display;
        }
        Playable primary = getPrimaryNow();
        return primary != null ? primary.getDisplay() : alternativeValue;
    }

    @Override
    public long getDurationMs() throws UnavailableResourceException {
        return getPrimary().getDurationMs();
    }

    @Override
    public long getDurationMs(long timeOut, TimeUnit unit) throws UnavailableResourceException, TimeoutException {
        return getPrimary(timeOut, unit).getDurationMs();
    }

    @Override
    public long getDurationNow(long alternativeValue) throws UnavailableResourceException {
        Playable primary = getPrimaryNow();
        return primary != null ? primary.getDurationMs() : alternativeValue;
    }

    @Override
    public @Nullable String getAlbumCoverUrl() {
        String albumCoverUrl = spotifyTrack.getAlbumCoverUrl();
        if (!Strings.isNullOrEmpty(albumCoverUrl)) {
            return albumCoverUrl;
        }
        try {
            return getPrimary().getAlbumCoverUrl();
        } catch (UnavailableResourceException e) {
            throw new CommandRuntimeException(e);
        }
    }

    @Override
    public PlaylistItem export(Playlist playlist, User user, Session session) {
        return spotifyTrack.exhaustiveMatch(
            track -> new Song(track, user, playlist, session),
            episode -> new Episode(episode, user, playlist)
        );
    }

    @Override
    public Source getSource() {
        return Source.SPOTIFY;
    }

    @Override
    public Playable fetch() {
        if (!isDone() && loading.compareAndSet(false, true)) {
            try {
                EagerFetchQueue.submitFetch(() -> StaticSessionProvider.consumeSession((CheckedConsumer<Session>) session -> {
                    SpotifyRedirectService spotifyRedirectService = new SpotifyRedirectService(Aiode.get().getFilebrokerApi(), session, Aiode.get().getAudioManager().getYouTubeService());
                    spotifyRedirectService.redirectTrack(this);
                }));
            } catch (RejectedExecutionException e) {
                cancel();
                throw e;
            }
        }
        return this;
    }
}
