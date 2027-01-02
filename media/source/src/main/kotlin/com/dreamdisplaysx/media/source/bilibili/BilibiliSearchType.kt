package com.dreamdisplaysx.media.source.bilibili

/**
 * Media-type filter for the Bilibili search panel. Matches the [BilibiliSearchItem.mediaType] field
 * returned by the search API ("video", "media_bangumi", "pgc").
 */
enum class BilibiliSearchType(val apiName: String, val labelKey: String) {
    ALL("all", "dreamdisplaysx.sort.bilibili.all"),
    VIDEO("video", "dreamdisplaysx.sort.bilibili.video"),
    BANGUMI("media_bangumi", "dreamdisplaysx.sort.bilibili.bangumi"),
    MOVIE("pgc", "dreamdisplaysx.sort.bilibili.movie");

    /** True when this filter would include [item]. */
    fun matches(item: BilibiliSearchItem): Boolean = apiName == "all" || item.mediaType == apiName
}
