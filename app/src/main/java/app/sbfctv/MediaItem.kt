package app.sbfctv

data class MediaItem(
    val title: String,
    val streamUrl: String,
    val group: String = "",
    val logo: String = "",
    val category: String = "Diğer"
)
