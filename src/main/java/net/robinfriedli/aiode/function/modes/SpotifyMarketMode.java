package net.robinfriedli.aiode.function.modes;

import net.robinfriedli.aiode.audio.spotify.SpotifyContext;
import net.robinfriedli.aiode.concurrent.ThreadContext;
import net.robinfriedli.exec.AbstractNestedModeWrapper;
import org.jetbrains.annotations.NotNull;
import se.michaelthelin.spotify.enums.CountryCode;

import java.util.concurrent.Callable;

/**
 * Set the Spotify market used for requests in the current {@link SpotifyContext}.
 */
public class SpotifyMarketMode extends AbstractNestedModeWrapper {

    private final CountryCode market;

    public SpotifyMarketMode(CountryCode market) {
        this.market = market;
    }

    @Override
    public <E> @NotNull Callable<E> wrap(@NotNull Callable<E> callable) {
        return () -> {
            SpotifyContext spotifyContext = ThreadContext.Current.get().getOrCompute(SpotifyContext.class, SpotifyContext::new);
            spotifyContext.setMarket(market);
            return callable.call();
        };
    }
}
