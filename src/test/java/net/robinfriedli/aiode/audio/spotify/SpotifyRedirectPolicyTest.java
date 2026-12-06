package net.robinfriedli.aiode.audio.spotify;

import org.testng.annotations.Test;

import java.time.LocalDate;
import java.util.List;

import static org.testng.Assert.*;

public class SpotifyRedirectPolicyTest {

    @Test
    public void refreshOnlyAfterExistingTwentyEightDayThreshold() {
        LocalDate today = LocalDate.of(2026, 12, 5);
        assertTrue(SpotifyRedirectPolicy.requiresRefresh(null, today));
        assertFalse(SpotifyRedirectPolicy.requiresRefresh(today.minusDays(27), today));
        assertFalse(SpotifyRedirectPolicy.requiresRefresh(today.minusDays(28), today));
        assertTrue(SpotifyRedirectPolicy.requiresRefresh(today.minusDays(29), today));
    }

    @Test
    public void preferredQueryOnlyWhenThereMayBeMoreCandidates() {
        assertFalse(SpotifyRedirectPolicy.requiresPreferredQuery(0L, 0L, 0));
        assertFalse(SpotifyRedirectPolicy.requiresPreferredQuery(null, null, 0));
        assertFalse(SpotifyRedirectPolicy.requiresPreferredQuery(20L, 1L, 20));
        assertFalse(SpotifyRedirectPolicy.requiresPreferredQuery(20L, null, 20));
        assertFalse(SpotifyRedirectPolicy.requiresPreferredQuery(null, 1L, 20));
        assertTrue(SpotifyRedirectPolicy.requiresPreferredQuery(21L, 2L, 20));
        assertTrue(SpotifyRedirectPolicy.requiresPreferredQuery(21L, null, 20));
        assertTrue(SpotifyRedirectPolicy.requiresPreferredQuery(null, 2L, 20));
        assertTrue(SpotifyRedirectPolicy.requiresPreferredQuery(21L, 2L, 0));
        assertTrue(SpotifyRedirectPolicy.requiresPreferredQuery(null, null, 20));
    }

    @Test
    public void preferredUploaderOutranksCloserMetadata() {
        record Candidate(boolean preferred, int distance) {
        }
        Candidate exact = new Candidate(false, 0);
        Candidate preferred = new Candidate(true, 50);
        Candidate betterPreferred = new Candidate(true, 5);
        assertSame(SpotifyRedirectPolicy.bestCandidate(List.of(preferred, exact, betterPreferred),
            Candidate::preferred, Candidate::distance), betterPreferred);
        assertSame(SpotifyRedirectPolicy.bestCandidate(List.of(preferred, exact),
            Candidate::preferred, Candidate::distance), preferred);
        assertSame(SpotifyRedirectPolicy.bestCandidate(List.of(exact), Candidate::preferred, Candidate::distance), exact);
        assertNull(SpotifyRedirectPolicy.bestCandidate(List.<Candidate>of(), Candidate::preferred, Candidate::distance));
    }

    @Test
    public void equalScoresRetainOriginalLastEncounteredTieBehaviour() {
        record Candidate(String id, boolean preferred, int distance) {
        }
        Candidate first = new Candidate("first", true, 1);
        Candidate second = new Candidate("second", true, 1);
        assertSame(SpotifyRedirectPolicy.bestCandidate(List.of(first, second),
            Candidate::preferred, Candidate::distance), second);
    }
}
