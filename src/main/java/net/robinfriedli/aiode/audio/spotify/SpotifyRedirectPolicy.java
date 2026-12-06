package net.robinfriedli.aiode.audio.spotify;

import java.time.LocalDate;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

final class SpotifyRedirectPolicy {

    static final int REFRESH_AGE_DAYS = 28;

    private SpotifyRedirectPolicy() {
    }

    static boolean requiresRefresh(LocalDate lastUpdated, LocalDate today) {
        return lastUpdated == null || lastUpdated.isBefore(today.minusDays(REFRESH_AGE_DAYS));
    }

    static boolean requiresPreferredQuery(Long fullCount, Long pages, int resultSize) {
        if ((pages != null && pages > 1) || (fullCount != null && fullCount > resultSize)) {
            return true;
        }
        if (resultSize == 0) {
            return false;
        }
        boolean countKnown = fullCount != null && fullCount >= resultSize;
        boolean pagesKnown = pages != null && pages >= 1;
        return !countKnown && !pagesKnown;
    }

    /**
     * Preferred uploader is the primary criterion. Preserve the old last-encountered tie behaviour.
     */
    static <T> T bestCandidate(List<T> candidates, Predicate<T> preferred, ToIntFunction<T> distance) {
        T best = null;
        boolean bestPreferred = false;
        int bestDistance = Integer.MAX_VALUE;
        for (T candidate : candidates) {
            boolean candidatePreferred = preferred.test(candidate);
            int candidateDistance = distance.applyAsInt(candidate);
            if (
                best == null
                    || (candidatePreferred && !bestPreferred)
                    || (candidatePreferred == bestPreferred && candidateDistance <= bestDistance)
            ) {
                best = candidate;
                bestPreferred = candidatePreferred;
                bestDistance = candidateDistance;
            }
        }
        return best;
    }
}
