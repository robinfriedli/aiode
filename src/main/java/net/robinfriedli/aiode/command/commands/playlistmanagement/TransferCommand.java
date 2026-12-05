package net.robinfriedli.aiode.command.commands.playlistmanagement;

import net.robinfriedli.aiode.Aiode;
import net.robinfriedli.aiode.audio.spotify.SpotifyTrack;
import net.robinfriedli.aiode.audio.spotify.SpotifyTrackKind;
import net.robinfriedli.aiode.audio.spotify.SpotifyTrackResultHandler;
import net.robinfriedli.aiode.audio.spotify.SpotifyUri;
import net.robinfriedli.aiode.audio.youtube.*;
import net.robinfriedli.aiode.command.CommandContext;
import net.robinfriedli.aiode.command.CommandManager;
import net.robinfriedli.aiode.command.commands.AbstractSourceDecidingCommand;
import net.robinfriedli.aiode.command.widget.widgets.FilebrokerTransferPaginationWidget;
import net.robinfriedli.aiode.entities.*;
import net.robinfriedli.aiode.entities.xml.CommandContribution;
import net.robinfriedli.aiode.exceptions.ForbiddenCommandException;
import net.robinfriedli.aiode.exceptions.InvalidCommandException;
import net.robinfriedli.aiode.exceptions.NoResultsFoundException;
import net.robinfriedli.aiode.exceptions.UnavailableResourceException;
import net.robinfriedli.aiode.filebroker.FilebrokerUploaderPolicy;
import net.robinfriedli.aiode.util.SearchEngine;
import net.robinfriedli.filebroker.FilebrokerApi;
import org.hibernate.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.michaelthelin.spotify.model_objects.specification.AlbumSimplified;
import se.michaelthelin.spotify.model_objects.specification.PlaylistSimplified;
import se.michaelthelin.spotify.model_objects.specification.Track;

import java.net.URI;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.regex.Pattern;

public class TransferCommand extends AbstractSourceDecidingCommand {

    private static final long MAX_OUTSTANDING_TRANSFERS = 1000;

    private static final Logger LOGGER = LoggerFactory.getLogger(TransferCommand.class);
    private static final Pattern SPOTIFY_ID = Pattern.compile("[a-zA-Z0-9]{22}");
    private static final Pattern YOUTUBE_ID = Pattern.compile("[a-zA-Z0-9_-]{11}");

    public TransferCommand(CommandContribution commandContribution, CommandContext context, CommandManager commandManager, String commandString, boolean requiresInput, String identifier, String description, Category category) {
        super(commandContribution, context, commandManager, commandString, requiresInput, identifier, description, category);
    }

    @Override
    public void doRun() throws Exception {
        String input = getCommandInput().trim();
        if (argumentSet("status") || input.isBlank()) {
            if (!input.isBlank()) {
                throw new InvalidCommandException("The status argument does not accept a search term");
            }
            showStatus();
            return;
        }

        requireTransferPermission();

        if (SpotifyUri.isSpotifyUri(input)) {
            submitSpotifyReference(SpotifyUri.parse(input));
        } else if (input.matches("(?is)^https?://.*")) {
            submitUrl(input);
        } else if (getSource().isLocal() && argumentSet("list")) {
            if (argumentSet("own")) {
                throw new InvalidCommandException("The own argument is only supported for Spotify");
            }
            submitLocalPlaylist(input);
        } else if (getSource().isSpotify()) {
            withSpotifyAuthorization(() -> {
                searchSpotify(input);
                return null;
            });
        } else if (getSource().isYouTube()) {
            if (argumentSet("own") || argumentSet("album")) {
                throw new InvalidCommandException("The own and album arguments are only supported for Spotify");
            }
            searchYouTube(input);
        } else {
            throw new InvalidCommandException("Select Spotify or YouTube, or a local playlist using the local and list arguments");
        }
    }

    @Override
    public void withUserResponse(Object option) throws Exception {
        requireTransferPermission();
        List<?> options = option instanceof Collection<?> collection ? new ArrayList<>(collection) : List.of(option);
        for (Object selected : options) {
            if (selected instanceof Track || selected instanceof PlaylistSimplified || selected instanceof AlbumSimplified) {
                withSpotifyAuthorization(() -> {
                    submitOption(selected);
                    return null;
                });
            } else {
                submitOption(selected);
            }
        }
    }

    private void requireTransferPermission() {
        var securityManager = Aiode.get().getSecurityManager();
        var user = getContext().getUser();
        if (!securityManager.isAdmin(user) && !securityManager.isSupporter(user)) {
            throw new ForbiddenCommandException(user, getCommandContribution(), "supporters and administrators");
        }
    }

    private <T> T withSpotifyAuthorization(Callable<T> callable) throws Exception {
        return argumentSet("own") ? runWithLogin(callable) : runWithCredentials(callable);
    }

    private void submitUrl(String input) throws Exception {
        URI uri;
        try {
            uri = URI.create(input);
        } catch (IllegalArgumentException e) {
            throw new InvalidCommandException("Invalid URL");
        }
        if (uri.getHost() == null) {
            throw new InvalidCommandException("Invalid URL");
        }

        SpotifyUri spotifyUri = SpotifyUri.parseUrl(uri);
        if (spotifyUri != null) {
            submitSpotifyReference(spotifyUri);
            return;
        }

        YouTubeUri youTubeUri = YouTubeUri.parseUrl(uri, argumentSet("list"));
        if (youTubeUri == null) {
            throw new InvalidCommandException("Only Spotify and YouTube URLs can be transferred");
        }
        if (argumentSet("own") || argumentSet("album")) {
            throw new InvalidCommandException("The own and album arguments are only supported for Spotify");
        }

        if (youTubeUri.playlist()) {
            submitYouTubePlaylist(youTubeService().playlistForId(youTubeUri.id()));
        } else {
            submitSingle(youtubeId(youTubeUri.id(), null));
        }
    }

    private void submitSpotifyReference(SpotifyUri spotifyUri) throws Exception {
        String id = spotifyUri.getId();
        switch (spotifyUri.getType()) {
            case TRACK -> submitSingle(spotifyId(id, null));
            case PLAYLIST -> withSpotifyAuthorization(() -> {
                var playlist = getSpotifyService().getPlaylist(id);
                submitSpotifyPlaylist(playlist.getName(), id);
                return null;
            });
            case ALBUM -> withSpotifyAuthorization(() -> {
                var album = getSpotifyService().getAlbum(id);
                submitSpotifyAlbum(album.getName(), id);
                return null;
            });
            default ->
                throw new InvalidCommandException("Only Spotify tracks, playlists and albums can be transferred");
        }
    }

    private void searchSpotify(String input) throws Exception {
        int limit = getArgumentValueWithTypeOrElse("select", Integer.class, 10);
        if (argumentSet("list")) {
            List<PlaylistSimplified> playlists = argumentSet("own")
                ? getSpotifyService().searchOwnPlaylist(input, limit)
                : getSpotifyService().searchPlaylist(input, limit);
            choose(playlists, PlaylistSimplified::getName);
        } else if (argumentSet("album")) {
            choose(getSpotifyService().searchAlbum(input, argumentSet("own"), limit), AlbumSimplified::getName);
        } else {
            List<Track> tracks = getSpotifyService().searchTrack(input, argumentSet("own"), limit);
            if (tracks.size() > 1 && !argumentSet("select")) {
                SpotifyTrackResultHandler handler = new SpotifyTrackResultHandler(getContext().getGuild(), getContext().getSession());
                submitOption(handler.getBestResult(input, tracks));
            } else {
                choose(tracks, track -> SpotifyTrack.wrap(track).getDisplay());
            }
        }
    }

    private void searchYouTube(String input) throws Exception {
        if (argumentSet("list")) {
            if (argumentSet("select")) {
                choose(youTubeService().searchSeveralPlaylists(getArgumentValueWithTypeOrElse("select", Integer.class, 10), input), YouTubePlaylist::getTitle);
            } else {
                submitYouTubePlaylist(youTubeService().searchPlaylist(input));
            }
        } else if (argumentSet("select")) {
            choose(youTubeService().searchSeveralVideos(getArgumentValueWithTypeOrElse("select", Integer.class, 10), input), YouTubeVideo::display);
        } else {
            submitOption(youTubeService().searchVideo(input));
        }
    }

    private <T> void choose(List<T> options, Function<T, String> display) throws Exception {
        if (options.isEmpty()) {
            throw new NoResultsFoundException("No results found");
        }
        if (options.size() > 1 && argumentSet("select")) {
            askQuestion(options, display);
        } else {
            submitOption(options.getFirst());
        }
    }

    private void submitOption(Object option) throws Exception {
        switch (option) {
            case Track track -> submitSingle(spotifyId(track.getId(), track.getName()));
            case PlaylistSimplified playlist -> submitSpotifyPlaylist(playlist.getName(), playlist.getId());
            case AlbumSimplified album -> submitSpotifyAlbum(album.getName(), album.getId());
            case YouTubeVideo video -> submitSingle(youtubeId(video.getVideoId(), video.getDisplay()));
            case YouTubePlaylist playlist -> submitYouTubePlaylist(playlist);
            case null -> throw new NoResultsFoundException("No results found");
            default -> throw new InvalidCommandException("Unsupported transfer source");
        }
    }

    private void submitSpotifyPlaylist(String title, String id) throws Exception {
        List<SpotifyTrack> tracks = getSpotifyService().getPlaylistTracks(id);
        List<SourceId> sources = tracks.stream()
            .map(track -> track.getKind() == SpotifyTrackKind.TRACK ? spotifyId(track.getId(), track.getName()) : null)
            .toList();
        submit(sources, "spotify:playlist:" + id, Objects.requireNonNullElse(title, "Spotify playlist"));
    }

    private void submitSpotifyAlbum(String title, String id) throws Exception {
        List<SourceId> sources = getSpotifyService().getAlbumTracks(id).stream()
            .map(track -> track == null ? null : spotifyId(track.getId(), track.getName()))
            .toList();
        submit(sources, "spotify:album:" + id, Objects.requireNonNullElse(title, "Spotify album"));
    }

    private void submitYouTubePlaylist(YouTubePlaylist playlist) throws Exception {
        if (playlist == null) {
            throw new NoResultsFoundException("No YouTube playlist found");
        }
        youTubeService().populateList(playlist);
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Playlist resolution interrupted");
        }
        List<SourceId> sources = new ArrayList<>();
        for (HollowYouTubeVideo video : playlist.getVideos()) {
            if (video.isCanceled()) {
                sources.add(null);
                continue;
            }
            try {
                sources.add(youtubeId(video.getVideoId(), video.getDisplay()));
            } catch (UnavailableResourceException e) {
                sources.add(null);
            }
        }
        submit(sources, "youtube:playlist:" + playlist.getId(), Objects.requireNonNullElse(playlist.getTitle(), "YouTube playlist"));
    }

    private void submitLocalPlaylist(String name) throws Exception {
        Playlist playlist = SearchEngine.searchLocalList(getContext().getSession(), name);
        if (playlist == null) {
            throw new NoResultsFoundException("No local playlist found for '" + name + "'");
        }
        // The stored IDs are sufficient. Do not reload Spotify tracks or YouTube videos.
        List<SourceId> sources = new ArrayList<>();
        for (PlaylistItem item : playlist.getItemsSorted()) {
            if (item instanceof Song song) {
                sources.add(spotifyId(song.getId(), song.getName()));
            } else if (item instanceof Video video) {
                String redirectedId = video.getRedirectedSpotifyId();
                if (redirectedId != null && !redirectedId.isBlank()) {
                    sources.add(video.getRedirectedSpotifyKind() == null || video.getRedirectedSpotifyKind().asEnum() == SpotifyTrackKind.TRACK
                        ? spotifyId(redirectedId, video.getSpotifyTrackName()) : null);
                } else {
                    sources.add(youtubeId(video.getId(), video.getTitle()));
                }
            } else {
                // Episodes, generic URLs and existing filebroker entries are not transfer tasks.
                sources.add(null);
            }
        }
        submit(sources, "local:playlist:" + playlist.getPk(), Objects.requireNonNullElse(playlist.getName(), "Local playlist"));
    }

    private void submitSingle(SourceId source) throws Exception {
        if (source == null) {
            throw new InvalidCommandException("The selected item has no transferable source ID");
        }
        submit(List.of(source), null, null);
    }

    private void submit(List<SourceId> sources, String sourceKey, String collectionTitle) throws Exception {
        Map<String, SourceId> unique = new LinkedHashMap<>();
        for (SourceId source : sources) {
            if (source != null) {
                unique.putIfAbsent(source.key(), source);
            }
        }
        if (unique.isEmpty()) {
            throw new NoResultsFoundException("No transferable Spotify tracks or YouTube videos found");
        }
        if (unique.size() > 10000) {
            throw new InvalidCommandException("Filebroker collections support at most 10000 items");
        }

        int skipped = sources.size() - unique.size();
        String guildId = getContext().getGuild().getId();
        Session session = getContext().getSession();
        // An existing source collection must also be synchronized if the source has shrunk to one item.
        boolean grouped = sourceKey != null && (unique.size() > 1 || session.createSelectionQuery(
                "select count(g) from FilebrokerTransferGroup g where g.sourceKey = :sourceKey", Long.class
            )
            .setParameter("sourceKey", sourceKey)
            .getSingleResult() > 0);

        // Keep expensive HTTP lookups outside the submission transaction. Grouped transfers still
        // need worker processing even when all of their posts already exist.
        FilebrokerApi.PostDetailed existingPost = null;
        SourceId singleSource = unique.values().iterator().next();
        if (!grouped && unique.size() == 1) {
            existingPost = findExistingPost(singleSource);
            if (singleSource.title() == null) {
                String title = existingPost == null ? resolveSourceTitle(singleSource) : existingPost.getTitle();
                singleSource = new SourceId(singleSource.spotifyId(), singleSource.youTubeId(), title);
                unique.put(singleSource.key(), singleSource);
            }
        }
        FilebrokerApi.PostDetailed preferredPost = existingPost;
        if (preferredPost == null) {
            long outstanding = session.createSelectionQuery(
                    """
                        select count(t) from FilebrokerTransfer t
                        where t.guildId = :guildId
                          and t.status in :statuses
                        """,
                    Long.class
                )
                .setParameter("guildId", guildId)
                .setParameterList("statuses", List.of(
                    FilebrokerTransferStatus.PENDING,
                    FilebrokerTransferStatus.IN_PROGRESS,
                    FilebrokerTransferStatus.FAILED_RETRY
                ))
                .getSingleResult();

            if (outstanding + unique.size() > MAX_OUTSTANDING_TRANSFERS) {
                throw new InvalidCommandException(
                    "This server can have at most "
                        + MAX_OUTSTANDING_TRANSFERS
                        + " outstanding transfers. Currently outstanding: "
                        + outstanding
                );
            }
        }
        Long groupPk = invoke(() -> {
            FilebrokerTransferGroup group = null;
            if (grouped) {
                group = new FilebrokerTransferGroup(
                    sourceKey,
                    Objects.requireNonNullElse(truncate(collectionTitle, 255), "Transferred playlist")
                );
                session.persist(group);
            }
            for (SourceId source : unique.values()) {
                FilebrokerTransfer transfer = new FilebrokerTransfer(
                    guildId,
                    source.spotifyId(),
                    source.youTubeId(),
                    truncate(source.title(), 300),
                    group
                );
                if (preferredPost != null) {
                    transfer.completeWithExistingPost(preferredPost.getPk());
                }
                session.persist(transfer);
            }
            return group == null ? null : group.getPk();
        });
        String message = preferredPost != null
            ? "The selected item already exists in filebroker (post #" + preferredPost.getPk() + ")."
            : "Submitted " + unique.size() + " transfer(s)" + (groupPk == null ? "" : " in group #" + groupPk) + ".";
        if (skipped > 0) {
            message += " Skipped " + skipped + " duplicate or unsupported item(s).";
        }
        if (groupPk != null) {
            message += " The filebroker collection will be synchronized when all items have been resolved.";
        }
        sendSuccess(message);
    }

    private FilebrokerApi.PostDetailed findExistingPost(SourceId source) throws InterruptedException {
        Session session = getContext().getSession();
        Long postPk;
        if (source.spotifyId() != null) {
            postPk = SpotifyRedirectIndex.queryExistingIndex(session, source.spotifyId())
                .map(SpotifyRedirectIndex::getFileBrokerPk)
                .orElse(null);
        } else {
            postPk = YouTubeRedirectIndex.queryExistingIndex(session, source.youTubeId())
                .map(YouTubeRedirectIndex::getFileBrokerPk)
                .orElse(null);
        }
        if (postPk == null) {
            return null;
        }
        try {
            return FilebrokerUploaderPolicy.findPreferredPost(Aiode.get().getFilebrokerApi(), postPk);
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            LOGGER.warn("Failed to validate existing filebroker post {}; deferring to worker", postPk, e);
            return null;
        }
    }

    private String resolveSourceTitle(SourceId source) throws InterruptedException {
        try {
            if (source.spotifyId() != null) {
                return withSpotifyAuthorization(() -> getSpotifyService().getTrack(source.spotifyId()).getName());
            }
            return youTubeService().requireVideoForId(source.youTubeId()).getDisplay();
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            // A directly supplied ID can still be transferred if a catalogue lookup fails.
            LOGGER.warn("Failed to resolve title for {}; deferring to worker", source.key(), e);
            return null;
        }
    }

    private static String truncate(String title, int length) {
        if (title == null || title.isBlank()) {
            return null;
        }
        String normalized = title.strip();
        return normalized.codePointCount(0, normalized.length()) <= length
            ? normalized : normalized.substring(0, normalized.offsetByCodePoints(0, length));
    }

    private void showStatus() {
        CommandContext context = getContext();
        FilebrokerTransferPaginationWidget widget = new FilebrokerTransferPaginationWidget(
            context.getGuildContext().getWidgetRegistry(),
            context.getGuild(),
            context.getChannel()
        );
        widget.initialise();
    }

    private YouTubeService youTubeService() {
        return Aiode.get().getAudioManager().getYouTubeService();
    }

    private static SourceId spotifyId(String id, String title) {
        return id != null && SPOTIFY_ID.matcher(id).matches() ? new SourceId(id, null, title) : null;
    }

    private static SourceId youtubeId(String id, String title) {
        return id != null && YOUTUBE_ID.matcher(id).matches() ? new SourceId(null, id, title) : null;
    }

    @Override
    public void onSuccess() {
        // Submission and status responses are sent explicitly.
    }

    private record SourceId(
        String spotifyId,
        String youTubeId,
        String title
    ) {
        String key() {
            return spotifyId != null
                ? "spotify:" + spotifyId
                : "youtube:" + youTubeId;
        }
    }
}
