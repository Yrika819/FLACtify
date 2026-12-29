package com.flactify.viewmodel

/** What a library refresh found, for a short message on the library screen. */
sealed interface LibraryRefreshResult {
    data class Checked(val added: Int, val removed: Int) : LibraryRefreshResult
    data object Failed : LibraryRefreshResult

    val message: String
        get() = when (this) {
            Failed -> "フォルダを確認できませんでした"
            is Checked -> listOfNotNull(
                "${added}曲を追加".takeIf { added > 0 },
                "${removed}曲を削除".takeIf { removed > 0 }
            ).joinToString("、").ifEmpty { "新しい曲はありません" }
        }
}
