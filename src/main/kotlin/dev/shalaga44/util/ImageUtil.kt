package dev.shalaga44.util

object ImageUtil {

    private val allowedMimeTypes = setOf(
        "image/png",
        "image/jpeg",
        "image/webp",
        "image/gif"
    )

    fun isSupportedMimeType(contentType: String?): Boolean {
        return contentType != null && allowedMimeTypes.contains(contentType)
    }

    fun attachmentFilename(
        prefix: String,
        id: Int,
        imageUrl: String,
        spoiler: Boolean = true
    ): String {
        val extension =
            imageUrl.substringBefore("?")
                .substringAfterLast("/")
                .substringAfterLast(".", "png")
                .lowercase()

        val marker =
            if (spoiler) "SPOILER_" else ""

        return "$marker${prefix}-${id}.$extension"
    }
}