package net.robinfriedli.aiode.filebroker

import net.robinfriedli.filebroker.FilebrokerApi
import org.apache.commons.text.similarity.LevenshteinDistance
import java.util.*

object FilebrokerSearchResultHandler {

    private val editDistance = LevenshteinDistance.getDefaultInstance()
    private val normalizationRegex = Regex("[^\\p{L}\\p{N}]+")

    @JvmStatic
    fun rankPosts(
        searchTerm: String,
        posts: List<FilebrokerApi.Post>
    ): List<FilebrokerApi.Post> {
        val normalized = normalize(searchTerm)

        return posts
            .map { post -> Pair(post, scorePost(normalized, post)) }
            .sortedByDescending { postScored -> postScored.second }
            .map { postScored -> postScored.first }
    }

    @JvmStatic
    fun rankCollections(
        searchTerm: String,
        collections: List<FilebrokerApi.PostCollection>
    ): List<FilebrokerApi.PostCollection> {
        val normalized = normalize(searchTerm)

        return collections
            .map { collection -> Pair(collection, similarity(normalized, normalize(collection.title))) }
            .sortedByDescending { collectionScored -> collectionScored.second }
            .map { collectionScored -> collectionScored.first }
    }

    private fun scorePost(
        searchTerm: String,
        post: FilebrokerApi.Post
    ): Double {
        val metadata = post.s3_object_metadata

        val titles = listOf(
            normalize(post.title),
            normalize(metadata.title)
        ).filter { it.isNotEmpty() }.distinct()

        val secondaryMetadata = listOf(
            normalize(metadata.artist),
            normalize(metadata.album_artist),
            normalize(metadata.album)
        ).filter { it.isNotEmpty() }.distinct()

        val candidates = buildList {
            for (title in titles) {
                add(title)

                for (prefix in secondaryMetadata) {
                    add("$prefix $title")
                }
            }
        }

        val titleScore = candidates.maxOfOrNull {
            similarity(searchTerm, it)
        } ?: 0.0

        val metadataScore = secondaryMetadata.maxOfOrNull {
            similarity(searchTerm, it)
        } ?: 0.0

        // Prefer title matches over matches against secondary metadata.
        return maxOf(titleScore, metadataScore * 0.9)
    }

    private fun similarity(left: String, right: String): Double {
        if (left.isEmpty() || right.isEmpty()) {
            return 0.0
        }

        return maxOf(
            normalizedSimilarity(left, right),
            normalizedSimilarity(sortWords(left), sortWords(right))
        )
    }

    private fun normalizedSimilarity(left: String, right: String): Double {
        val maxLength = maxOf(left.length, right.length)

        return if (maxLength == 0) {
            0.0
        } else {
            1.0 - editDistance.apply(left, right).toDouble() / maxLength
        }
    }

    private fun sortWords(value: String): String {
        return value.split(' ').sorted().joinToString(" ")
    }

    private fun normalize(value: String?): String {
        return value
            ?.lowercase(Locale.ROOT)
            ?.replace(normalizationRegex, " ")
            ?.trim()
            .orEmpty()
    }
}
