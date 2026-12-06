package net.robinfriedli.aiode.audio.playables.containers

import net.robinfriedli.aiode.audio.Playable
import net.robinfriedli.aiode.audio.playables.AbstractSinglePlayableContainer
import net.robinfriedli.aiode.audio.playables.PlayableContainer
import net.robinfriedli.aiode.audio.playables.PlayableContainerProvider
import net.robinfriedli.aiode.audio.playables.PlayableFactory
import net.robinfriedli.aiode.audio.youtube.YouTubeVideo
import org.springframework.stereotype.Component

class YouTubeVideoPlayableContainer(video: YouTubeVideo) : AbstractSinglePlayableContainer<YouTubeVideo>(video) {
    override fun doLoadPlayable(playableFactory: PlayableFactory): Playable {
        return playableFactory.createPlayable(getItem())
    }
}

@Component
class YouTubeVideoPlayableContainerProvider : PlayableContainerProvider<YouTubeVideo> {
    override fun getType(): Class<YouTubeVideo> = YouTubeVideo::class.java

    override fun getPlayableContainer(item: YouTubeVideo): PlayableContainer<YouTubeVideo> =
        YouTubeVideoPlayableContainer(item)
}
