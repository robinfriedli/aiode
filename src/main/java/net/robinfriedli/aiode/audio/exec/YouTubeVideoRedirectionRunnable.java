package net.robinfriedli.aiode.audio.exec;

import net.robinfriedli.aiode.audio.youtube.YouTubeRedirectService;
import net.robinfriedli.aiode.audio.youtube.YouTubeVideo;
import net.robinfriedli.aiode.exceptions.UnavailableResourceException;
import net.robinfriedli.aiode.filebroker.FilebrokerPlayableWrapper;
import net.robinfriedli.aiode.persist.StaticSessionProvider;
import net.robinfriedli.filebroker.FilebrokerApi;
import org.hibernate.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

public class YouTubeVideoRedirectionRunnable implements TrackLoadingRunnable<YouTubeVideo> {

    private static final Logger LOGGER = LoggerFactory.getLogger(YouTubeVideoRedirectionRunnable.class);
    private final List<YouTubeVideo> videos;
    private final FilebrokerApi filebrokerApi;

    public YouTubeVideoRedirectionRunnable(FilebrokerApi filebrokerApi, Collection<? extends YouTubeVideo> videos) {
        this.filebrokerApi = filebrokerApi;
        this.videos = new ArrayList<>(videos);
    }

    @Override
    public void addItems(Collection<YouTubeVideo> items) {
        videos.addAll(items);
    }

    @Override
    public List<YouTubeVideo> getItems() {
        return videos;
    }

    @Override
    public void handleCancellation() {
        videos.forEach(video -> video.completeFilebrokerRedirect(null));
    }

    @Override
    public void loadItem(YouTubeVideo video) {
        StaticSessionProvider.consumeSession(session -> {
            try {
                loadItem(video, session);
            } catch (RuntimeException e) {
                LOGGER.error("Failed to resolve YouTube filebroker redirect", e);
                video.completeFilebrokerRedirect(null);
            }
        });
    }

    private void loadItem(YouTubeVideo video, Session session) {
        FilebrokerPlayableWrapper post = null;
        try {
            post = YouTubeRedirectService.findFilebrokerPost(session, filebrokerApi, video.getVideoId());
        } catch (UnavailableResourceException ignored) {
            // Private/deleted playlist item; the original video retains its unavailable state.
        } catch (RuntimeException e) {
            LOGGER.error("Failed to resolve YouTube filebroker redirect", e);
        } finally {
            video.completeFilebrokerRedirect(post);
        }
    }

    @Override
    public void doRun() {
        StaticSessionProvider.consumeSession(session -> {
            try {
                for (YouTubeVideo video : videos) {
                    if (Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    loadItem(video, session);
                }
            } catch (RuntimeException e) {
                LOGGER.error("Failed to resolve YouTube filebroker redirects", e);
            } finally {
                handleCancellation();
            }
        });
    }
}
