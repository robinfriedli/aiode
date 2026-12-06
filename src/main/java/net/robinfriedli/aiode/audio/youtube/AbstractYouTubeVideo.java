package net.robinfriedli.aiode.audio.youtube;

import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import net.robinfriedli.aiode.Aiode;
import net.robinfriedli.aiode.audio.AbstractSoftCachedPlayable;
import net.robinfriedli.aiode.audio.Playable;
import net.robinfriedli.aiode.concurrent.EagerFetchQueue;
import net.robinfriedli.aiode.exceptions.UnavailableResourceException;
import net.robinfriedli.aiode.filebroker.FilebrokerPlayableWrapper;
import net.robinfriedli.aiode.persist.StaticSessionProvider;
import net.robinfriedli.filebroker.FilebrokerApi;
import org.hibernate.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shared redirect state for fully loaded and hollow YouTube videos.
 */
public abstract class AbstractYouTubeVideo extends AbstractSoftCachedPlayable implements YouTubeVideo {

    private static final Logger LOGGER = LoggerFactory.getLogger(AbstractYouTubeVideo.class);

    private final AtomicBoolean loadingFilebrokerRedirect = new AtomicBoolean();

    @Nullable
    private volatile CompletableFuture<FilebrokerPlayableWrapper> filebrokerRedirect;

    @Override
    public synchronized boolean prepareFilebrokerRedirect() {
        if (filebrokerRedirect != null) {
            return false;
        }
        filebrokerRedirect = new CompletableFuture<>();
        return true;
    }

    @Override
    public synchronized void completeFilebrokerRedirect(@Nullable FilebrokerPlayableWrapper post) {
        if (filebrokerRedirect != null) {
            filebrokerRedirect.complete(post);
        }
    }

    @Nullable
    private FilebrokerPlayableWrapper getFilebrokerPostNow() {
        var redirect = filebrokerRedirect;
        return redirect == null ? null : redirect.getNow(null);
    }

    @Override
    public boolean isRedirectedToFilebroker() {
        return getFilebrokerPostNow() != null;
    }

    @Override
    public String getPlaybackUrl() throws UnavailableResourceException {
        var redirect = filebrokerRedirect;
        if (redirect != null) {
            try {
                FilebrokerPlayableWrapper post;
                try {
                    post = redirect.get(100, TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    fetch();
                    post = redirect.get(3, TimeUnit.MINUTES);
                }

                if (post != null) {
                    return post.getPlaybackUrl();
                }
            } catch (TimeoutException e) {
                // A cancelled or delayed loading batch must not block playback indefinitely.
                redirect.complete(null);
                FilebrokerPlayableWrapper post = redirect.getNow(null);
                if (post != null) {
                    return post.getPlaybackUrl();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new UnavailableResourceException(e);
            } catch (ExecutionException e) {
                throw new UnavailableResourceException(e);
            }
        }
        return YouTubeVideo.super.getPlaybackUrl();
    }

    @Nullable
    @Override
    public AudioTrack getCached() {
        var redirect = filebrokerRedirect;
        if (redirect != null && !redirect.isDone()) {
            // A preloaded YouTube AudioTrack must not bypass a pending filebroker redirect.
            return null;
        }
        FilebrokerPlayableWrapper post = getFilebrokerPostNow();
        return post != null ? post.getCached() : super.getCached();
    }

    @Override
    public void setCached(AudioTrack audioTrack) {
        FilebrokerPlayableWrapper post = getFilebrokerPostNow();
        if (post != null) {
            post.setCached(audioTrack);
        } else {
            super.setCached(audioTrack);
        }
    }

    @Override
    public Playable fetch() {
        if (tryStartFilebrokerRedirect()) {
            whenVideoIdReady(() -> {
                try {
                    EagerFetchQueue.submitFetch(() -> {
                        try {
                            StaticSessionProvider.consumeSession(session ->
                                loadFilebrokerRedirect(session, Aiode.get().getFilebrokerApi())
                            );
                        } catch (RuntimeException e) {
                            LOGGER.error("Failed to eagerly resolve YouTube filebroker redirect", e);
                        } finally {
                            completeFilebrokerRedirect(null);
                        }
                    });
                } catch (RejectedExecutionException e) {
                    completeFilebrokerRedirect(null);
                    LOGGER.error("Could not submit YouTube redirect loading task", e);
                }
            });
        }
        return this;
    }

    protected void whenVideoIdReady(Runnable action) {
        action.run();
    }

    @Override
    public void resolveFilebrokerRedirect(Session session, FilebrokerApi filebrokerApi) {
        if (tryStartFilebrokerRedirect()) {
            loadFilebrokerRedirect(session, filebrokerApi);
        }
    }

    @Override
    public void cancelPendingFilebrokerRedirect() {
        if (tryStartFilebrokerRedirect()) {
            completeFilebrokerRedirect(null);
        }
    }

    private void loadFilebrokerRedirect(Session session, FilebrokerApi filebrokerApi) {
        FilebrokerPlayableWrapper post = null;
        try {
            post = YouTubeRedirectService.findFilebrokerPost(
                session,
                filebrokerApi,
                getVideoId()
            );
        } catch (UnavailableResourceException ignored) {
            // Private or deleted playlist item.
        } catch (RuntimeException e) {
            LOGGER.error("Failed to resolve YouTube filebroker redirect", e);
        } finally {
            completeFilebrokerRedirect(post);
        }
    }

    private boolean tryStartFilebrokerRedirect() {
        var redirect = filebrokerRedirect;
        return redirect != null
            && !redirect.isDone()
            && loadingFilebrokerRedirect.compareAndSet(false, true);
    }
}
