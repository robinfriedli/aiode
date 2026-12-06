package net.robinfriedli.aiode.audio.youtube;

import net.robinfriedli.aiode.filebroker.FilebrokerPlayableWrapper;
import net.robinfriedli.aiode.filebroker.FilebrokerUploaderPolicy;
import net.robinfriedli.filebroker.FilebrokerApi;
import org.hibernate.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Resolve the exact video ID through the persistent transfer mapping.
 *
 */
public final class YouTubeRedirectService {

    private static final Logger LOGGER = LoggerFactory.getLogger(YouTubeRedirectService.class);

    private YouTubeRedirectService() {
    }

    @Nullable
    public static FilebrokerPlayableWrapper findFilebrokerPost(Session session, FilebrokerApi api, String videoId) {
        try {
            Long postPk = findMappedPostPk(session, videoId);
            if (postPk == null) {
                return null;
            }
            FilebrokerApi.PostDetailed post = api.getPostAsync(postPk).get(10, TimeUnit.SECONDS);
            return new FilebrokerPlayableWrapper(new FilebrokerApi.Post(post));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            if (e.getCause() instanceof FilebrokerApi.InvalidHttpResponseException filebrokerApiException && filebrokerApiException.getStatus() == 403) {
                LOGGER.warn("Filebroker post for redirected youtube video {} has become unavailable", videoId);
            } else {
                LOGGER.error("Failed to load filebroker post for redirected youtube video " + videoId, e);
            }
            return null;
        }
    }

    /**
     * Strict path for Spotify refresh: distinguish a missing mapping from a request failure.
     */
    @Nullable
    public static FilebrokerApi.PostDetailed findAccessibleFilebrokerPost(Session session, FilebrokerApi api, String videoId)
        throws InterruptedException, ExecutionException, TimeoutException {
        Long postPk = findMappedPostPk(session, videoId);
        return postPk == null ? null : FilebrokerUploaderPolicy.findAccessiblePost(api, postPk);
    }

    @Nullable
    private static Long findMappedPostPk(Session session, String videoId) {
        // Scalar projection avoids returning an entity cached before a transfer-worker upsert.
        return session.createSelectionQuery("select fileBrokerPk from YouTubeRedirectIndex where youTubeId = :id", Long.class)
            .setParameter("id", videoId).uniqueResult();
    }
}
