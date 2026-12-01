package io.github.markcollege2026droid.issuetracker.agentb.data.remote

object LinkHeaderParser {
    private val NEXT_PAGE_REGEX = Regex("""<[^>]*[?&]page=(\d+)[^>]*>;\s*rel="next"""")

    fun parseNextPage(linkHeader: String?): Int? {
        if (linkHeader.isNullOrBlank()) return null
        return NEXT_PAGE_REGEX.find(linkHeader)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }
}
