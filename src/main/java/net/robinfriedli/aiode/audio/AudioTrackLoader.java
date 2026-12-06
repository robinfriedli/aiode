package net.robinfriedli.aiode.audio;

import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioItem;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.util.concurrent.*;

/**
 * Loads an {@link AudioTrack} or {@link AudioPlaylist} from lavaplayer from any given URL which then can be played by
 * lavaplayer's {@link AudioPlayer}
 */
public class AudioTrackLoader {

    private final AudioPlayerManager playerManager;
    private final Logger logger;

    public AudioTrackLoader(AudioPlayerManager playerManager) {
        this.playerManager = playerManager;
        logger = LoggerFactory.getLogger(getClass());
    }

    /**
     * Load an {@link AudioTrack} or {@link AudioPlaylist} via an identifier. This is usually its URL or a YouTube
     * search query, if preceded by the prefix "ytsearch:"
     *
     * @param identifier the url or YouTube search query
     * @return the loaded {@link AudioTrack} or {@link AudioPlaylist} or the resulting {@link FriendlyException} or null
     */
    @Nullable
    public AudioItem loadByIdentifier(String identifier) {
        return loadByIdentifier(identifier, 2, TimeUnit.MINUTES);
    }

    /**
     * Load an {@link AudioTrack} or {@link AudioPlaylist} via an identifier. This is usually its URL or a YouTube
     * search query, if preceded by the prefix "ytsearch:"
     *
     * @param identifier the url or YouTube search query
     * @param timeout    amount of time to wait for result
     * @param unit       unit of time
     * @return the loaded {@link AudioTrack} or {@link AudioPlaylist} or the resulting {@link FriendlyException} or null
     */
    @Nullable
    public AudioItem loadByIdentifier(String identifier, long timeout, TimeUnit unit) {
        try {
            return loadByIdentifierStrict(identifier, timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (TimeoutException e) {
            return null;
        }
    }

    /**
     * Like loadByIdentifier, but a timeout or interruption is not a definitive search miss.
     */
    @Nullable
    public AudioItem loadByIdentifierStrict(String identifier) throws InterruptedException, TimeoutException {
        return loadByIdentifierStrict(identifier, 2, TimeUnit.MINUTES);
    }

    @Nullable
    public AudioItem loadByIdentifierStrict(String identifier, long timeout, TimeUnit unit)
        throws InterruptedException, TimeoutException {
        CompletableFuture<AudioItem> result = new CompletableFuture<>();
        playerManager.loadItem(identifier, new AudioLoadResultHandler() {
            @Override
            public void trackLoaded(AudioTrack audioTrack) {
                result.complete(audioTrack);
            }

            @Override
            public void playlistLoaded(AudioPlaylist audioPlaylist) {
                result.complete(audioPlaylist);
            }

            @Override
            public void noMatches() {
                result.cancel(false);
            }

            @Override
            public void loadFailed(FriendlyException e) {
                result.completeExceptionally(e);
                if (e.severity != FriendlyException.Severity.COMMON) {
                    logger.error("lavaplayer threw an exception while loading track " + identifier, e);
                }
            }
        });

        try {
            return result.get(timeout, unit);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            } else if (cause != null) {
                throw new RuntimeException(cause);
            }

            throw new RuntimeException(e);
        } catch (CancellationException e) {
            return null;
        }
    }

}
