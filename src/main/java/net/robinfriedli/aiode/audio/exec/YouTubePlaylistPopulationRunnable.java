package net.robinfriedli.aiode.audio.exec;

import net.robinfriedli.aiode.Aiode;
import net.robinfriedli.aiode.audio.youtube.YouTubePlaylist;
import net.robinfriedli.aiode.audio.youtube.YouTubeService;
import net.robinfriedli.aiode.audio.youtube.YouTubeVideo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

public class YouTubePlaylistPopulationRunnable implements TrackLoadingRunnable<YouTubePlaylist> {

    private final List<YouTubePlaylist> youTubePlaylistsToLoad;
    private final YouTubeService youTubeService;

    public YouTubePlaylistPopulationRunnable(YouTubeService youTubeService, YouTubePlaylist... playlists) {
        this(Arrays.asList(playlists), youTubeService);
    }

    public YouTubePlaylistPopulationRunnable(List<YouTubePlaylist> youTubePlaylistsToLoad, YouTubeService youTubeService) {
        this.youTubePlaylistsToLoad = new ArrayList<>(youTubePlaylistsToLoad);
        this.youTubeService = youTubeService;
    }

    @Override
    public void addItems(Collection<YouTubePlaylist> items) {
        youTubePlaylistsToLoad.addAll(items);
    }

    @Override
    public List<YouTubePlaylist> getItems() {
        return youTubePlaylistsToLoad;
    }

    @Override
    public void handleCancellation() {
        youTubePlaylistsToLoad.forEach(playlist -> {
            playlist.cancelLoading();
            playlist.getVideos().forEach(YouTubeVideo::cancelPendingFilebrokerRedirect);
        });
    }

    @Override
    public void loadItem(YouTubePlaylist item) throws Exception {
        youTubeService.populateList(item);
        new YouTubeVideoRedirectionRunnable(Aiode.get().getFilebrokerApi(), item.getVideos()).doRun();
    }
}
