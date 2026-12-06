package net.robinfriedli.aiode.audio.youtube;

import net.robinfriedli.aiode.exceptions.UnavailableResourceException;

import java.util.concurrent.*;

/**
 * Placeholder for an unloaded YouTube playlist item.
 */
public class HollowYouTubeVideo extends AbstractYouTubeVideo {

    private final CompletableFuture<String> title = new CompletableFuture<>();
    private final CompletableFuture<String> id = new CompletableFuture<>();
    private final CompletableFuture<Long> duration = new CompletableFuture<>();
    private volatile boolean canceled = false;
    private volatile boolean isHollow = true;

    @Override
    public String getDisplay() throws UnavailableResourceException {
        return getCompleted(title);
    }

    public void setTitle(String title) {
        isHollow = false;
        this.title.complete(title);
    }

    @Override
    public String getDisplay(long timeOut, TimeUnit unit) throws UnavailableResourceException, TimeoutException {
        return getWithTimeout(title, timeOut, unit);
    }

    @Override
    public String getDisplayNow(String alternativeValue) throws UnavailableResourceException {
        return getNow(title, alternativeValue);
    }

    @Override
    public String getVideoId() throws UnavailableResourceException {
        return getCompleted(id);
    }

    public void setId(String id) {
        isHollow = false;
        this.id.complete(id);
    }

    @Override
    public long getDuration() throws UnavailableResourceException {
        return getCompleted(duration);
    }

    public void setDuration(long duration) {
        isHollow = false;
        this.duration.complete(duration);
    }

    @Override
    public long getDuration(long timeOut, TimeUnit unit) throws UnavailableResourceException, TimeoutException {
        return getWithTimeout(duration, timeOut, unit);
    }

    @Override
    public long getDurationNow(long alternativeValue) throws UnavailableResourceException {
        return getNow(duration, alternativeValue);
    }

    public void cancel() {
        canceled = true;
        title.cancel(false);
        id.cancel(false);
        duration.cancel(false);
    }

    public boolean isCanceled() {
        return canceled;
    }

    public void awaitCompletion() {
        try {
            title.get(5, TimeUnit.MINUTES);
            id.get(5, TimeUnit.MINUTES);
            duration.get(5, TimeUnit.MINUTES);
        } catch (TimeoutException e) {
            throw new RuntimeException("Waiting for video timed out", e);
        } catch (InterruptedException | ExecutionException | CancellationException ignored) {
        }
    }

    public boolean isHollow() {
        return isHollow;
    }

    public boolean isDone() {
        return title.isDone() && id.isDone() && duration.isDone();
    }

    public void markLoading() {
        isHollow = false;
    }

    @Override
    protected void whenVideoIdReady(Runnable action) {
        id.whenComplete((videoId, error) -> {
            if (error != null) {
                completeFilebrokerRedirect(null);
            } else {
                action.run();
            }
        });
    }

    private <E> E getCompleted(CompletableFuture<E> future) throws UnavailableResourceException {
        try {
            return future.get(3, TimeUnit.MINUTES);
        } catch (InterruptedException | ExecutionException e) {
            throw new RuntimeException(e);
        } catch (TimeoutException e) {
            throw new RuntimeException("Video loading timed out", e);
        } catch (CancellationException e) {
            throw new UnavailableResourceException();
        }
    }

    private <E> E getWithTimeout(CompletableFuture<E> future, long time, TimeUnit unit) throws UnavailableResourceException, TimeoutException {
        try {
            return future.get(time, unit);
        } catch (InterruptedException | ExecutionException e) {
            throw new RuntimeException(e);
        } catch (CancellationException e) {
            throw new UnavailableResourceException();
        }
    }

    private <E> E getNow(CompletableFuture<E> future, E alternativeValue) throws UnavailableResourceException {
        try {
            return future.getNow(alternativeValue);
        } catch (CompletionException e) {
            throw new RuntimeException(e);
        } catch (CancellationException e) {
            throw new UnavailableResourceException();
        }
    }

}
