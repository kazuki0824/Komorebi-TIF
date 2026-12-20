package com.beeregg2001.komorebi.common

/** ライブ一覧・ミニチャンネル一覧・番組表で共用する放送種別。 */
object LiveChannelCategories {
    private val networkTypes = listOf("GR", "BS", "CS", "CATV", "SKY", "BS4K")
    private val typesWithoutCatv = networkTypes - "CATV"
    val orderedTypes = networkTypes + listOf("TV", "INPUT")

    // HDMI 等のパススルー入力には番組表がない。
    fun epgTypes(backend: String?): List<String> = when (backend) {
        "TIF" -> listOf("GR", "BS", "CS", "TV")
        "KONOMITV" -> networkTypes
        else -> typesWithoutCatv
    }

    fun label(type: String): String = when (type) {
        "GR" -> "地デジ"
        "SKY" -> "スカパー"
        "TV" -> "その他のTV"
        "INPUT" -> "外部入力"
        else -> type
    }
}
