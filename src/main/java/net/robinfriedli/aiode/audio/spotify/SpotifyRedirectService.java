package net.robinfriedli.aiode.audio.spotify;

import com.google.common.base.Strings;
import com.sedmelluq.discord.lavaplayer.track.AudioItem;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import net.robinfriedli.aiode.Aiode;
import net.robinfriedli.aiode.audio.AudioTrackLoader;
import net.robinfriedli.aiode.audio.UrlPlayable;
import net.robinfriedli.aiode.audio.spotify.SpotifyTrackRedirect.ResolvedPlayables;
import net.robinfriedli.aiode.audio.youtube.YouTubeRedirectService;
import net.robinfriedli.aiode.audio.youtube.YouTubeService;
import net.robinfriedli.aiode.audio.youtube.YouTubeVideo;
import net.robinfriedli.aiode.audio.youtube.YouTubeVideoImpl;
import net.robinfriedli.aiode.boot.ShutdownableExecutorService;
import net.robinfriedli.aiode.concurrent.LoggingThreadFactory;
import net.robinfriedli.aiode.filebroker.FilebrokerPlayableWrapper;
import net.robinfriedli.aiode.filebroker.FilebrokerUploaderPolicy;
import net.robinfriedli.aiode.persist.StaticSessionProvider;
import net.robinfriedli.filebroker.FilebrokerApi;
import org.apache.commons.text.similarity.LevenshteinDistance;
import org.hibernate.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.michaelthelin.spotify.model_objects.specification.AlbumSimplified;
import se.michaelthelin.spotify.model_objects.specification.ArtistSimplified;
import se.michaelthelin.spotify.model_objects.specification.ShowSimplified;

import javax.annotation.Nullable;
import java.io.IOException;
import java.rmi.RemoteException;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;

/**
 * Resolves Spotify tracks to playable resources and revalidates their persisted redirects on demand.
 */
public class SpotifyRedirectService {

    private static final ExecutorService SINGLE_THREAD_EXECUTOR_SERVICE = Executors.newSingleThreadExecutor(new LoggingThreadFactory("spotify-redirect-service-pool"));

    static {
        Aiode.SHUTDOWNABLES.add(new ShutdownableExecutorService(SINGLE_THREAD_EXECUTOR_SERVICE));
    }

    private final FilebrokerApi filebrokerApi;
    private final Logger logger = LoggerFactory.getLogger(getClass());
    private final Session session;
    private final YouTubeService youTubeService;

    public SpotifyRedirectService(FilebrokerApi filebrokerApi, Session session, YouTubeService youTubeService) {
        this.filebrokerApi = filebrokerApi;
        this.session = session;
        this.youTubeService = youTubeService;
    }

    @SuppressWarnings("SynchronizationOnLocalVariableOrMethodParameter")
    public void redirectTrack(SpotifyTrackRedirect redirect) throws IOException {
        synchronized (redirect) {
            if (redirect.isDone()) {
                return;
            }

            redirect.markLoading();
            try {
                SpotifyTrack track = redirect.getSpotifyTrack();
                String spotifyId = track.getId();
                SpotifyRedirectIndexStore.Snapshot previous = Strings.isNullOrEmpty(spotifyId)
                    ? null
                    : session.doReturningWork(connection -> SpotifyRedirectIndexStore.read(connection, spotifyId));
                Resolution result = resolve(track, previous);
                if (redirect.complete(result.playables()) && !Strings.isNullOrEmpty(spotifyId)) {
                    LocalDate today = LocalDate.now();
                    persist(
                        spotifyId,
                        track.getKind().name(),
                        previous,
                        result.mapping(),
                        result.refreshed() ? today : null,
                        result.playables().isEmpty() ? null : today
                    );
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RemoteException("Interrupted while loading Spotify redirect", e);
            } finally {
                redirect.complete(ResolvedPlayables.EMPTY);
            }
        }
    }

    private Resolution resolve(SpotifyTrack track, SpotifyRedirectIndexStore.Snapshot previous) throws InterruptedException {
        SpotifyRedirectIndexStore.Mapping old = previous == null ? SpotifyRedirectIndexStore.Mapping.EMPTY : previous.mapping();
        boolean requiresRefresh = previous == null || SpotifyRedirectPolicy.requiresRefresh(previous.lastUpdated(), LocalDate.now());

        // IntelliJ ternary formatter bug https://youtrack.jetbrains.com/issue/IDEA-359203?utm_source=chatgpt.com
        // @formatter:off
        Lookup<FilebrokerApi.PostDetailed> cachedPost = old.filebrokerPk() == null
            ? Lookup.empty()
            : attempt(
                "load mapped filebroker post " + old.filebrokerPk(),
                () -> FilebrokerUploaderPolicy.findAccessiblePost(filebrokerApi, old.filebrokerPk())
            );
        // @formatter:on
        if (
            cachedPost.value() != null && (
                !requiresRefresh
                    || FilebrokerUploaderPolicy.isPreferredUploader(filebrokerApi, cachedPost.value().getCreate_user().getPk())
            )
        ) {
            return Resolution.filebroker(new FilebrokerApi.Post(cachedPost.value()), old, false);
        }

        // Only a confirmed unavailable post may be invalidated. A transient error never permits a different search
        // result to replace a potentially permanent mapping.
        boolean cachedPostUnavailable = old.filebrokerPk() != null
            && !cachedPost.failed()
            && cachedPost.value() == null;

        SpotifyRedirectIndexStore.Mapping base = cachedPostUnavailable
            ? old.withFilebrokerPk(null)
            : old;

        // Always search filebroker before external redirects, regardless of their age.
        Lookup<FilebrokerApi.Post> search = findFilebrokerPostForSpotifyTrack(track);
        boolean canReplacePost = !cachedPost.failed() && !search.failed();
        if (search.value() != null) {
            return Resolution.filebroker(
                search.value(),
                canReplacePost
                    ? base.withFilebrokerPk(search.value().getPk())
                    : base,
                canReplacePost
            );
        }
        if (search.failed() && cachedPost.value() != null) {
            return Resolution.filebroker(new FilebrokerApi.Post(cachedPost.value()), old, false);
        }

        // An exact YouTube transfer may have been created since this Spotify index was saved.
        Lookup<FilebrokerApi.PostDetailed> indexedVideoPost = findYouTubeFilebrokerPost(old.youtubeId());
        if (indexedVideoPost.value() != null) {
            FilebrokerApi.Post post = new FilebrokerApi.Post(indexedVideoPost.value());
            return Resolution.filebroker(
                post,
                canReplacePost ? base.withFilebrokerPk(post.getPk()) : base,
                canReplacePost
            );
        }

        boolean fullRefresh = requiresRefresh || cachedPostUnavailable;
        Lookup<YouTubeVideoImpl> cachedVideo = null;
        Lookup<AudioTrack> cachedSoundCloud = null;
        if (!fullRefresh) {
            cachedVideo = loadYouTube(track, old.youtubeId());
            cachedSoundCloud = loadSoundCloud(old.soundCloudUri());
            boolean missingVideo = !Strings.isNullOrEmpty(old.youtubeId())
                && !cachedVideo.failed()
                && cachedVideo.value() == null;
            boolean missingSoundCloud = !Strings.isNullOrEmpty(old.soundCloudUri())
                && !cachedSoundCloud.failed()
                && cachedSoundCloud.value() == null;
            if (!missingVideo && !missingSoundCloud && (cachedVideo.value() != null || cachedSoundCloud.value() != null)) {
                // Reusing cached external mappings must not reset their expiration period.
                return Resolution.external(cachedVideo.value(), cachedSoundCloud.value(), base, false);
            }
        }

        // A search miss does not prove that the previously selected resource no longer exists.
        // Try the cached mapping as a fallback and retain its ID on transient failures.
        Lookup<YouTubeVideoImpl> video = attempt(
            "search YouTube for " + track.getId(),
            () -> youTubeService.findYouTubeVideoForSpotifyTrack(track)
        );
        boolean videoRefreshed = !video.failed();
        String videoId = null;
        if (video.value() != null) {
            videoId = video.value().getVideoId();
        } else if (!Strings.isNullOrEmpty(old.youtubeId())) {
            video = cachedVideo != null ? cachedVideo : loadYouTube(track, old.youtubeId());
            videoRefreshed &= !video.failed();
            if (video.failed() || video.value() != null) {
                videoId = old.youtubeId();
            }
        }

        boolean videoMappingsChecked = !indexedVideoPost.failed();
        if (video.value() != null && !Objects.equals(video.value().getVideoId(), old.youtubeId())) {
            Lookup<FilebrokerApi.PostDetailed> newVideoPost = findYouTubeFilebrokerPost(video.value().getVideoId());
            videoMappingsChecked &= !newVideoPost.failed();
            if (newVideoPost.value() != null) {
                FilebrokerApi.Post post = new FilebrokerApi.Post(newVideoPost.value());
                boolean persistPost = canReplacePost && videoMappingsChecked;
                SpotifyRedirectIndexStore.Mapping mapping = persistPost
                    ? new SpotifyRedirectIndexStore.Mapping(post.getPk(), video.value().getVideoId(), base.soundCloudUri())
                    : base;
                return Resolution.filebroker(post, mapping, persistPost);
            }
        }

        Lookup<AudioTrack> soundCloud = attempt(
            "search SoundCloud for " + track.getId(),
            () -> findSoundCloudTrackForSpotifyTrack(track)
        );
        boolean soundCloudRefreshed = !soundCloud.failed();
        String soundCloudUri = null;
        if (soundCloud.value() != null) {
            soundCloudUri = soundCloud.value().getInfo().uri;
        } else if (!Strings.isNullOrEmpty(old.soundCloudUri())) {
            soundCloud = cachedSoundCloud != null ? cachedSoundCloud : loadSoundCloud(old.soundCloudUri());
            soundCloudRefreshed &= !soundCloud.failed();
            if (soundCloud.failed() || soundCloud.value() != null) {
                soundCloudUri = old.soundCloudUri();
            }
        }
        boolean refreshed = canReplacePost && videoMappingsChecked && videoRefreshed && soundCloudRefreshed;

        if (cachedPost.value() != null && (!refreshed || (video.value() == null && soundCloud.value() == null))) {
            // The old non-preferred post is still playable. Do not replace it with a
            // partial or entirely unsuccessful revalidation.
            return Resolution.filebroker(new FilebrokerApi.Post(cachedPost.value()), old, refreshed);
        }

        Long postPk = refreshed ? null : base.filebrokerPk();
        SpotifyRedirectIndexStore.Mapping mapping = new SpotifyRedirectIndexStore.Mapping(postPk, videoId, soundCloudUri);
        return Resolution.external(video.value(), soundCloud.value(), mapping, refreshed);
    }

    private Lookup<FilebrokerApi.PostDetailed> findYouTubeFilebrokerPost(String videoId) throws InterruptedException {
        if (Strings.isNullOrEmpty(videoId)) {
            return Lookup.empty();
        }
        return attempt(
            "load filebroker mapping for YouTube video " + videoId,
            () -> YouTubeRedirectService.findAccessibleFilebrokerPost(session, filebrokerApi, videoId)
        );
    }

    private Lookup<YouTubeVideoImpl> loadYouTube(SpotifyTrack track, String videoId) throws InterruptedException {
        if (Strings.isNullOrEmpty(videoId)) {
            return Lookup.empty();
        }
        return attempt("load YouTube video " + videoId, () -> {
            YouTubeVideo video = youTubeService.getVideoForIdStrict(videoId);
            if (video == null) {
                return null;
            }
            YouTubeVideoImpl result = new YouTubeVideoImpl(track.getDisplay(), video.getVideoId(), video.getDuration());
            result.setRedirectedSpotifyTrack(track);
            return result;
        });
    }

    private Lookup<AudioTrack> loadSoundCloud(String uri) throws InterruptedException {
        if (Strings.isNullOrEmpty(uri)) {
            return Lookup.empty();
        }
        return attempt("load SoundCloud track " + uri, () -> {
            AudioTrackLoader loader = new AudioTrackLoader(Aiode.get().getAudioManager().getPlayerManager());
            AudioItem item = loader.loadByIdentifierStrict(uri);
            return item instanceof AudioTrack audioTrack ? audioTrack : null;
        });
    }

    private <T> Lookup<T> attempt(String description, CheckedLookup<T> operation) throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException();
        }
        try {
            T value = operation.get();
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }
            return value != null ? Lookup.found(value) : Lookup.empty();
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }
            logger.warn("Failed to " + description, e);
            return Lookup.failure();
        }
    }

    private void persist(
        String spotifyId,
        String kind,
        SpotifyRedirectIndexStore.Snapshot previous,
        SpotifyRedirectIndexStore.Mapping mapping,
        LocalDate refreshedOn,
        LocalDate usedOn
    ) {
        try {
            SINGLE_THREAD_EXECUTOR_SERVICE.execute(() -> {
                try {
                    StaticSessionProvider.consumeSession(writeSession -> {
                        boolean saved = writeSession.doReturningWork(connection -> SpotifyRedirectIndexStore.persist(
                            connection, spotifyId, kind, previous, mapping, refreshedOn, usedOn
                        ));
                        if (!saved) {
                            logger.debug("Spotify redirect {} changed during resolution; keeping the concurrent write", spotifyId);
                        }
                    });
                } catch (RuntimeException e) {
                    logger.error("Failed to persist Spotify redirect " + spotifyId, e);
                }
            });
        } catch (RejectedExecutionException e) {
            logger.debug("Spotify redirect persistence is shutting down", e);
        }
    }

    @FunctionalInterface
    private interface CheckedLookup<T> {
        T get() throws Exception;
    }

    // A missing resource is not a request failure. A partial search may return a value despite a failure.
    private record Lookup<T>(@Nullable T value, boolean failed) {
        static <T> Lookup<T> found(T value) {
            return new Lookup<>(Objects.requireNonNull(value), false);
        }

        static <T> Lookup<T> empty() {
            return new Lookup<>(null, false);
        }

        static <T> Lookup<T> failure() {
            return new Lookup<>(null, true);
        }
    }

    private record Resolution(ResolvedPlayables playables, SpotifyRedirectIndexStore.Mapping mapping,
                              boolean refreshed) {
        static Resolution filebroker(FilebrokerApi.Post post, SpotifyRedirectIndexStore.Mapping mapping, boolean refreshed) {
            return new Resolution(new ResolvedPlayables(new FilebrokerPlayableWrapper(post), null, null), mapping, refreshed);
        }

        static Resolution external(@Nullable YouTubeVideoImpl video, @Nullable AudioTrack soundCloud,
                                   SpotifyRedirectIndexStore.Mapping mapping, boolean refreshed) {
            return new Resolution(new ResolvedPlayables(null, video, soundCloud != null ? new UrlPlayable(soundCloud) : null), mapping, refreshed);
        }
    }

    private Lookup<FilebrokerApi.Post> findFilebrokerPostForSpotifyTrack(SpotifyTrack spotifyTrack) throws InterruptedException {
        StringBuilder filebrokerQueryBuilder = new StringBuilder("(@type ~= \"audio\" OR @type ~= \"video\" OR music)");
        String trackName = spotifyTrack.getName();
        filebrokerQueryBuilder.append(" (@title ~= \"").append(trackName.replaceAll("[\"\\\\]", "_")).append("%\"");
        String trackNameWithParenthesisRemoved = trackName.replaceAll("\\(.*\\)|\\[.*]", "").trim().replaceAll("\\s+", " ");
        String trackNameWithHyphenRemoved = trackName.split("-")[0].trim();
        if (!trackNameWithParenthesisRemoved.isEmpty() && !trackNameWithParenthesisRemoved.equals(trackName)) {
            filebrokerQueryBuilder.append(" OR @title ~= \"").append(trackNameWithParenthesisRemoved.replaceAll("[\"\\\\]", "_")).append("%\"");
        }
        if (!trackNameWithHyphenRemoved.isEmpty() && !trackNameWithHyphenRemoved.equals(trackName)) {
            filebrokerQueryBuilder.append(" OR @title ~= \"").append(trackNameWithHyphenRemoved.replaceAll("[\"\\\\]", "_")).append("%\"");
        }
        filebrokerQueryBuilder.append(")");
        String[] artists = spotifyTrack.exhaustiveMatch(
            track -> Arrays.stream(track.getArtists()).map(ArtistSimplified::getName).toArray(String[]::new),
            episode -> Optional.ofNullable(episode.getShow()).map(show -> new String[]{show.getName()}).orElse(new String[0])
        );
        if (artists.length > 0) {
            filebrokerQueryBuilder.append(" (");
            for (int i = 0; i < artists.length; i++) {
                filebrokerQueryBuilder.append("@artist ~= \"%").append(artists[i].replaceAll("[\"\\\\]", "_")).append("%\"");
                if (i < artists.length - 1) {
                    filebrokerQueryBuilder.append(" OR ");
                }
            }
            filebrokerQueryBuilder.append(")");
        }

        String query = filebrokerQueryBuilder.toString();
        Lookup<FilebrokerApi.SearchResult> first = attempt(
            "search filebroker for " + spotifyTrack.getId(),
            () -> filebrokerApi
                .searchPostsAsync(query, null, null)
                .get(10, TimeUnit.SECONDS)
        );
        if (first.failed()) {
            return Lookup.failure();
        }
        FilebrokerApi.SearchResult searchResult = first.value();
        List<FilebrokerApi.Post> posts = searchResult.getPosts();
        if (posts == null) {
            posts = List.of();
        }

        boolean failed = false;
        // Even if a preferred post is already on page one, the best preferred post
        // might have been excluded by the unfiltered pagination.
        if (SpotifyRedirectPolicy.requiresPreferredQuery(
            searchResult.getFull_count(),
            searchResult.getPages(),
            posts.size()
        )) {
            String preferredQuery = query + " " + FilebrokerUploaderPolicy.preferredUploaderFilter(filebrokerApi);
            Lookup<FilebrokerApi.SearchResult> preferred = attempt(
                "search preferred filebroker uploads for " + spotifyTrack.getId(),
                () -> filebrokerApi
                    .searchPostsAsync(preferredQuery, null, null)
                    .get(10, TimeUnit.SECONDS)
            );
            failed = preferred.failed();
            if (!failed) {
                List<FilebrokerApi.Post> preferredPosts = preferred.value().getPosts();
                if (preferredPosts != null && !preferredPosts.isEmpty()) {
                    posts = preferredPosts;
                }
            }
        }

        if (posts.isEmpty()) {
            return failed ? Lookup.failure() : Lookup.empty();
        }

        String album = spotifyTrack.exhaustiveMatch(
            track -> Optional.ofNullable(track.getAlbum()).map(AlbumSimplified::getName).orElse(""),
            episode -> Optional.ofNullable(episode.getShow()).map(ShowSimplified::getName).orElse("")
        );
        LevenshteinDistance distance = LevenshteinDistance.getDefaultInstance();
        FilebrokerApi.Post best = SpotifyRedirectPolicy.bestCandidate(
            posts,
            post -> FilebrokerUploaderPolicy.isPreferredUploader(filebrokerApi, post.getCreate_user().getPk()),
            post -> {
                int titleDistance = distance.apply(trackName, Objects.requireNonNullElse(post.getTitle(), ""));
                String artist = Objects.requireNonNullElse(post.getS3_object_metadata().getArtist(), "");
                int artistDistance = Arrays.stream(artists)
                    .mapToInt(name -> distance.apply(name, artist))
                    .min()
                    .orElse(artist.length());
                int albumDistance = distance.apply(album, Objects.requireNonNullElse(post.getS3_object_metadata().getAlbum(), ""));
                return titleDistance + artistDistance + albumDistance;
            }
        );
        // The unfiltered candidate is usable for playback even if the preferred search failed.
        return new Lookup<>(best, failed);
    }

    @Nullable
    private AudioTrack findSoundCloudTrackForSpotifyTrack(SpotifyTrack spotifyTrack) throws InterruptedException, TimeoutException {
        String trackName = spotifyTrack.getName();
        String trackNameWithParenthesisRemoved = trackName.replaceAll("\\(.*\\)|\\[.*]", "").trim().replaceAll("\\s+", " ").toLowerCase();
        String trackNameWithHyphenRemoved = trackName.split("-")[0].trim().toLowerCase();
        String[] artists = spotifyTrack.exhaustiveMatch(
            track -> Arrays.stream(track.getArtists()).map(ArtistSimplified::getName).toArray(String[]::new),
            episode -> Optional.ofNullable(episode.getShow()).map(show -> new String[]{show.getName()}).orElse(new String[0])
        );
        String artist = artists.length > 0 ? artists[0] : "";

        if ((Strings.isNullOrEmpty(trackName) || trackName.isBlank())) {
            return null;
        }

        AudioTrackLoader audioTrackLoader = new AudioTrackLoader(Aiode.get().getAudioManager().getPlayerManager());
        AudioItem audioItem = audioTrackLoader.loadByIdentifierStrict(String.format("scsearch:%s %s", trackName, artist));
        if (!(audioItem instanceof AudioPlaylist audioPlaylist)) {
            return null;
        }

        List<AudioTrack> tracks = audioPlaylist.getTracks();
        LevenshteinDistance levenshteinDistance = LevenshteinDistance.getDefaultInstance();
        Map<Integer, AudioTrack> tracksByLevenshteinDistance = new HashMap<>();
        for (AudioTrack track : tracks) {
            long duration = track.getDuration();
            if (Strings.isNullOrEmpty(track.getInfo().uri)
                || Strings.isNullOrEmpty(track.getInfo().title)
                || !(track.getInfo().title.toLowerCase().contains(trackName.toLowerCase()) || track.getInfo().title.contains(trackNameWithParenthesisRemoved) || track.getInfo().title.contains(trackNameWithHyphenRemoved))
                || !(track.getInfo().author != null && Arrays.stream(artists).anyMatch(a -> track.getInfo().author.toLowerCase().contains(a.toLowerCase())))
                || Math.abs(spotifyTrack.getDurationMs() - duration) > 10000) {
                continue;
            }

            Integer titleDistance = levenshteinDistance.apply(trackName, Objects.requireNonNullElse(track.getInfo().title, ""));

            String author = Objects.requireNonNullElse(track.getInfo().author, "");
            int artistDistance = Arrays.stream(artists).mapToInt(a -> levenshteinDistance.apply(a, author)).min().orElseGet(() -> levenshteinDistance.apply(artist, author));

            tracksByLevenshteinDistance.put(titleDistance + artistDistance, track);
        }
        if (tracksByLevenshteinDistance.isEmpty()) {
            return null;
        }

        int bestScore = tracksByLevenshteinDistance.keySet().stream().mapToInt(Integer::intValue).min().getAsInt();
        return tracksByLevenshteinDistance.get(bestScore);
    }

}
