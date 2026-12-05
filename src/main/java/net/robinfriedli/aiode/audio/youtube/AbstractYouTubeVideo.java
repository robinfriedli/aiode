package net.robinfriedli.aiode.audio.youtube;

import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import net.robinfriedli.aiode.audio.AbstractSoftCachedPlayable;
import net.robinfriedli.aiode.exceptions.UnavailableResourceException;
import net.robinfriedli.aiode.filebroker.FilebrokerPlayableWrapper;

import javax.annotation.Nullable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Shared redirect state for fully loaded and hollow YouTube videos.
 */
public abstract class AbstractYouTubeVideo extends AbstractSoftCachedPlayable implements YouTubeVideo {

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
                FilebrokerPlayableWrapper post = redirect.get(3, TimeUnit.MINUTES);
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
}
