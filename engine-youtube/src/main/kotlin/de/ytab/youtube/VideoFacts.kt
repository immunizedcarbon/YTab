package de.ytab.youtube

import java.io.IOException
import org.json.JSONObject

enum class Visibility {
    Public,
    Unlisted,
    Private,
}

data class VideoFacts(
    val category: String = "",
    val visibility: Visibility? = null,
    val keywords: List<String> = emptyList(),
    val thumbnail: String = "",
) {
    override fun toString() = "VideoFacts(visibility=$visibility, keywords=${keywords.size})"
}

/** Mobile player responses often omit the microformat. Only the information view needs it. */
internal suspend fun InnerTube.videoFacts(id: String): VideoFacts {
    require(YoutubeLinks.videoPattern.matches(id))
    val response =
        post(
            "player",
            json("videoId" to id),
            fields =
                "videoDetails(videoId,keywords,thumbnail,isPrivate),microformat/playerMicroformatRenderer(externalVideoId,category,isUnlisted)",
        )
    val details = response.path("videoDetails")
    val metadata = response.path("microformat", "playerMicroformatRenderer")
    if (
        details.str("videoId") != id ||
            metadata.str("externalVideoId").let { it.isNotEmpty() && it != id }
    )
        throw IOException("Unexpected video information")
    return videoFacts(details, metadata)
}

internal fun videoFacts(details: JSONObject?, metadata: JSONObject?): VideoFacts {
    val isPrivate = details?.opt("isPrivate") as? Boolean
    val unlisted = metadata?.opt("isUnlisted") as? Boolean
    val visibility =
        when {
            isPrivate == true -> Visibility.Private
            unlisted == true -> Visibility.Unlisted
            isPrivate == false && unlisted == false -> Visibility.Public
            else -> null
        }
    return VideoFacts(
        metadata.str("category").trim(),
        visibility,
        details?.optJSONArray("keywords").keywords(),
        details.path("thumbnail").image(1280),
    )
}

private val licenseTitles = setOf("license", "licence", "lizenz", "licencia")

sealed interface VideoLicense {
    data class Declared(val text: String) : VideoLicense

    data object Default : VideoLicense
}

/** No section means unknown. A standard default is distinct from an explicit licence. */
internal fun videoLicense(secondary: JSONObject?): VideoLicense? {
    val container =
        secondary.path("metadataRowContainer", "metadataRowContainerRenderer") ?: return null
    container.optJSONArray("rows").eachObject { row ->
        val data = row.path("metadataRowRenderer")
        val title = data.path("title").caption().trim().trimEnd(':').lowercase()
        if (title in licenseTitles) {
            val contents =
                data
                    ?.optJSONArray("contents")
                    .objects()
                    .map { it.caption().trim() }
                    .filter { it.isNotBlank() }
            if (contents.isEmpty()) return null
            return VideoLicense.Declared(contents.joinToString(" · "))
        }
    }
    return VideoLicense.Default
}
