package org.koitharu.kotatsu.explore.ui.model

import org.koitharu.kotatsu.core.model.MangaSourceInfo
import org.koitharu.kotatsu.list.ui.model.ListModel
import org.koitharu.kotatsu.parsers.model.Manga

data class ExploreFeedHeader(
	val sourceCount: Int,
	val mangaCount: Int,
	val isLoading: Boolean,
) : ListModel {

	override fun areItemsTheSame(other: ListModel): Boolean = other is ExploreFeedHeader
}

data class ExploreFeedItem(
	val source: MangaSourceInfo,
	val manga: Manga,
) : ListModel {

	override fun areItemsTheSame(other: ListModel): Boolean =
		other is ExploreFeedItem && other.source.name == source.name && other.manga.id == manga.id
}

data class FeedSourceOptions(
	val sources: List<MangaSourceInfo>,
	val selectedSourceNames: Set<String>,
)
