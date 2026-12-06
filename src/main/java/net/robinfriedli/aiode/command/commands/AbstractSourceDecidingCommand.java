package net.robinfriedli.aiode.command.commands;

import net.robinfriedli.aiode.Aiode;
import net.robinfriedli.aiode.command.AbstractCommand;
import net.robinfriedli.aiode.command.CommandContext;
import net.robinfriedli.aiode.command.CommandManager;
import net.robinfriedli.aiode.discord.property.AbstractGuildProperty;
import net.robinfriedli.aiode.discord.property.GuildPropertyManager;
import net.robinfriedli.aiode.entities.xml.CommandContribution;
import net.robinfriedli.aiode.exceptions.CommandRuntimeException;
import net.robinfriedli.aiode.exceptions.InvalidCommandException;
import net.robinfriedli.aiode.exceptions.NoResultsFoundException;
import net.robinfriedli.aiode.filebroker.FilebrokerSearchResultHandler;
import net.robinfriedli.filebroker.FilebrokerApi;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Extension for commands that can search both YouTube and Spotify (e.g. the play, queue, add and search commands)
 * that returns the selected source based on the used arguments and the defaultSource property.
 */
public abstract class AbstractSourceDecidingCommand extends AbstractCommand {

    private static final Source DEFAULT_FALLBACK = Source.SPOTIFY;
    private static final Source DEFAULT_LIST_FALLBACK = Source.LOCAL;

    private static final int FILEBROKER_SEARCH_CANDIDATE_LIMIT = 100;

    private final Logger logger = LoggerFactory.getLogger(getClass());

    protected AbstractSourceDecidingCommand(CommandContribution commandContribution, CommandContext context, CommandManager commandManager, String commandString, boolean requiresInput, String identifier, String description, Category category) {
        super(commandContribution, context, commandManager, commandString, requiresInput, identifier, description, category);
    }

    protected Source getSource() {
        if (argumentSet("spotify")) {
            return Source.SPOTIFY;
        } else if (argumentSet("youtube")) {
            return Source.YOUTUBE;
        } else if (argumentSet("local")) {
            return Source.LOCAL;
        } else if (argumentSet("soundcloud")) {
            return Source.SOUNDCLOUD;
        } else if (argumentSet("filebroker")) {
            return Source.FILEBROKER;
        } else {
            return getDefaultSource();
        }
    }

    private Source getDefaultSource() {
        GuildPropertyManager guildPropertyManager = Aiode.get().getGuildPropertyManager();
        if (argumentSet("list")) {
            AbstractGuildProperty defaultListSourceProperty = guildPropertyManager.getProperty("defaultListSource");
            if (defaultListSourceProperty != null) {
                return getSourceForProperty(defaultListSourceProperty).orElse(DEFAULT_LIST_FALLBACK);
            }

            return DEFAULT_LIST_FALLBACK;
        } else {
            AbstractGuildProperty defaultSourceProperty = guildPropertyManager.getProperty("defaultSource");
            if (defaultSourceProperty != null) {
                return getSourceForProperty(defaultSourceProperty).orElse(DEFAULT_FALLBACK);
            }

            return DEFAULT_FALLBACK;
        }
    }

    private Optional<Source> getSourceForProperty(AbstractGuildProperty property) {
        return Arrays.stream(Source.values())
            .filter(source -> source.name().equals(property.get())).findAny();
    }

    protected enum Source {

        SPOTIFY,
        YOUTUBE,
        LOCAL,
        SOUNDCLOUD,
        FILEBROKER;

        public boolean isSpotify() {
            return this == SPOTIFY;
        }

        public boolean isYouTube() {
            return this == YOUTUBE;
        }

        public boolean isLocal() {
            return this == LOCAL;
        }

        public boolean isSoundCloud() {
            return this == SOUNDCLOUD;
        }

        public boolean isFilebroker() {
            return this == FILEBROKER;
        }
    }

    protected List<FilebrokerApi.Post> searchFilebrokerPosts(int resultLimit) {
        String query = getFilebrokerQuery();
        FilebrokerApi filebrokerApi = Aiode.get().getFilebrokerApi();

        FilebrokerApi.SearchResult searchResult = executeFilebrokerSearch(
            query,
            filebrokerApi.searchPostsAsync(
                query,
                null,
                getFilebrokerSearchLimit(resultLimit)
            )
        );

        List<FilebrokerApi.Post> posts = searchResult.getPosts();
        if (posts == null || posts.isEmpty()) {
            throw new NoResultsFoundException(
                "No filebroker posts found for query, check [the documentation](https://github.com/filebroker/filebroker-server/wiki/filebroker-query-cheat-sheet)."
            );
        }

        if (!argumentSet("query")) {
            posts = FilebrokerSearchResultHandler.rankPosts(
                getCommandInput(),
                posts
            );
        }

        return posts.subList(0, Math.min(resultLimit, posts.size()));
    }

    protected List<FilebrokerApi.PostCollection> searchFilebrokerCollections(int resultLimit) {
        String query = getFilebrokerQuery();
        FilebrokerApi filebrokerApi = Aiode.get().getFilebrokerApi();

        FilebrokerApi.SearchResult searchResult = executeFilebrokerSearch(
            query,
            filebrokerApi.searchPostCollectionsAsync(
                query,
                null,
                getFilebrokerSearchLimit(resultLimit)
            )
        );

        List<FilebrokerApi.PostCollection> collections = searchResult.getCollections();
        if (collections == null || collections.isEmpty()) {
            throw new NoResultsFoundException(
                "No filebroker collections found for query, check [the documentation](https://github.com/filebroker/filebroker-server/wiki/filebroker-query-cheat-sheet)."
            );
        }

        if (!argumentSet("query")) {
            collections = FilebrokerSearchResultHandler.rankCollections(
                getCommandInput(),
                collections
            );
        }

        return collections.subList(0, Math.min(resultLimit, collections.size()));
    }

    private String getFilebrokerQuery() {
        String input = getCommandInput();

        if (input.isBlank()) {
            throw new InvalidCommandException("No search term entered");
        }

        if (argumentSet("query")) {
            return input;
        }

        return "~\"" + input
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replaceAll("\\s+", " ")
            .trim() + "\"";
    }

    private int getFilebrokerSearchLimit(int resultLimit) {
        return argumentSet("query")
            ? resultLimit
            : FILEBROKER_SEARCH_CANDIDATE_LIMIT;
    }

    private FilebrokerApi.SearchResult executeFilebrokerSearch(
        String query,
        CompletableFuture<FilebrokerApi.SearchResult> searchResultCompletableFuture
    ) {
        try {
            return searchResultCompletableFuture.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof FilebrokerApi.InvalidHttpResponseException filebrokerApiException) {
                handleFilebrokerQueryException(query, filebrokerApiException);
            }

            logger.error("Failed to execute filebroker search", e);
            throw new NoResultsFoundException("Failed to execute filebroker search", e);
        } catch (TimeoutException e) {
            logger.warn("Filebroker search timed out", e);
            throw new NoResultsFoundException("Filebroker search timed out", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CommandRuntimeException(e);
        }
    }

    private void handleFilebrokerQueryException(String query, FilebrokerApi.InvalidHttpResponseException filebrokerApiException) {
        try {
            JSONObject errorObject = new JSONObject(filebrokerApiException.getBody());
            if (errorObject.getInt("error_code") == 400_010 && errorObject.has("compilation_errors")) {
                if (!argumentSet("query")) {
                    logger.error("Failed to compile generated filebroker query", filebrokerApiException);
                }
                StringBuilder errorMsgBuilder = new StringBuilder("Invalid filebroker query, check [the documentation](https://github.com/filebroker/filebroker-server/wiki/filebroker-query-cheat-sheet).");
                JSONArray compilationErrors = errorObject.getJSONArray("compilation_errors");
                if (!compilationErrors.isEmpty()) {
                    errorMsgBuilder.append(System.lineSeparator()).append("```").append(System.lineSeparator());
                    JSONObject compilationError = (JSONObject) compilationErrors.get(0);
                    JSONObject location = compilationError.getJSONObject("location");
                    int start = location.getInt("start");
                    int end = location.getInt("end");
                    int startIdx = Math.max(0, start - 25);
                    int endIdx = Math.min(query.length(), end + 25);
                    String queryPart = query.substring(startIdx, endIdx);
                    String marker;
                    if (end > start) {
                        marker = " ".repeat(start - startIdx) + "^" + "-".repeat(Math.max(0, end - start - 1)) + "^";
                    } else {
                        marker = " ".repeat(start - startIdx) + "^";
                    }
                    errorMsgBuilder.append(queryPart).append(System.lineSeparator()).append(marker);
                    String msg = compilationError.getString("msg");
                    errorMsgBuilder.append(System.lineSeparator()).append(msg);
                    errorMsgBuilder.append(System.lineSeparator()).append("```").append(System.lineSeparator());
                }
                throw new InvalidCommandException(errorMsgBuilder.toString());
            }
        } catch (JSONException | ClassCastException jsonException) {
            logger.error("Failed to deserialize error response body", jsonException);
        }
    }

}
