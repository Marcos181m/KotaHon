package org.koitharu.kotatsu.explore.ui

import androidx.collection.LongSet
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.core.model.MangaSourceInfo
import org.koitharu.kotatsu.core.os.AppShortcutManager
import org.koitharu.kotatsu.core.prefs.AppSettings
import org.koitharu.kotatsu.core.prefs.observeAsFlow
import org.koitharu.kotatsu.core.prefs.observeAsStateFlow
import org.koitharu.kotatsu.core.ui.BaseViewModel
import org.koitharu.kotatsu.core.ui.util.ReversibleAction
import org.koitharu.kotatsu.core.util.ext.MutableEventFlow
import org.koitharu.kotatsu.core.util.ext.call
import org.koitharu.kotatsu.core.util.ext.combine
import org.koitharu.kotatsu.core.util.ext.printStackTraceDebug
import org.koitharu.kotatsu.explore.data.MangaSourcesRepository
import org.koitharu.kotatsu.explore.domain.ExploreRepository
import org.koitharu.kotatsu.explore.ui.model.ExploreButtons
import org.koitharu.kotatsu.explore.ui.model.ExploreFeedHeader
import org.koitharu.kotatsu.explore.ui.model.ExploreFeedItem
import org.koitharu.kotatsu.explore.ui.model.FeedSourceOptions
import org.koitharu.kotatsu.explore.ui.model.MangaSourceItem
import org.koitharu.kotatsu.explore.ui.model.RecommendationsItem
import org.koitharu.kotatsu.list.ui.model.EmptyHint
import org.koitharu.kotatsu.list.ui.model.ListHeader
import org.koitharu.kotatsu.list.ui.model.ListModel
import org.koitharu.kotatsu.list.ui.model.LoadingState
import org.koitharu.kotatsu.list.ui.model.MangaCompactListModel
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import org.koitharu.kotatsu.suggestions.domain.SuggestionRepository
import javax.inject.Inject

@HiltViewModel
class ExploreViewModel @Inject constructor(
	private val settings: AppSettings,
	private val suggestionRepository: SuggestionRepository,
	private val exploreRepository: ExploreRepository,
	private val sourcesRepository: MangaSourcesRepository,
	private val shortcutManager: AppShortcutManager,
) : BaseViewModel() {

	val isGrid = settings.observeAsStateFlow(
		key = AppSettings.KEY_SOURCES_GRID,
		scope = viewModelScope + Dispatchers.IO,
		valueProducer = { isSourcesGridMode },
	)

	val isAllSourcesEnabled = settings.observeAsStateFlow(
		scope = viewModelScope + Dispatchers.IO,
		key = AppSettings.KEY_SOURCES_ENABLED_ALL,
		valueProducer = { isAllSourcesEnabled },
	)

	private val isSuggestionsEnabled = settings.observeAsFlow(
		key = AppSettings.KEY_SUGGESTIONS,
		valueProducer = { isSuggestionsEnabled },
	)

	val onOpenManga = MutableEventFlow<Manga>()
	val onActionDone = MutableEventFlow<ReversibleAction>()
	val onShowSuggestionsTip = MutableEventFlow<Unit>()
	val onShowFeedSources = MutableEventFlow<FeedSourceOptions>()
	private val _isFeedMode = MutableStateFlow(false)
	val isFeedMode: StateFlow<Boolean> = _isFeedMode
	private val isRandomLoading = MutableStateFlow(false)
	private val feedState = MutableStateFlow(ExploreFeedState())
	private val feedUiState = kotlinx.coroutines.flow.combine(_isFeedMode, feedState) { isFeedMode, feed ->
		ExploreFeedUiState(isFeedMode, feed)
	}

	val content: StateFlow<List<ListModel>> = isLoading.flatMapLatest { loading ->
		if (loading) {
			flowOf(getLoadingStateList())
		} else {
			createContentFlow()
		}
	}.stateIn(viewModelScope + Dispatchers.Default, SharingStarted.Eagerly, getLoadingStateList())

	init {
		launchJob(Dispatchers.Default) {
			if (!settings.isSuggestionsEnabled && settings.isTipEnabled(TIP_SUGGESTIONS)) {
				onShowSuggestionsTip.call(Unit)
			}
		}
	}

	fun openRandom() {
		if (isRandomLoading.value) {
			return
		}
		launchJob(Dispatchers.Default) {
			isRandomLoading.value = true
			try {
				val manga = exploreRepository.findRandomManga(tagsLimit = 8)
				onOpenManga.call(manga)
			} finally {
				isRandomLoading.value = false
			}
		}
	}

	fun setFeedMode(isForYou: Boolean) {
		_isFeedMode.value = isForYou
		if (isForYou && !feedState.value.hasLoaded) {
			refreshFeed()
		}
	}

	fun showFeedSourcePicker() {
		launchJob(Dispatchers.IO) {
			val enabledSources = sourcesRepository.getEnabledSources()
			val sources = enabledSources.map { source ->
				source as? MangaSourceInfo ?: MangaSourceInfo(source, isEnabled = true, isPinned = false)
			}
			val selected = if (settings.isExploreFeedSourcesConfigured) {
				settings.exploreFeedSources
			} else {
				getDefaultFeedSourceNames(enabledSources)
			}
			onShowFeedSources.call(FeedSourceOptions(sources, selected))
		}
	}

	fun setFeedSources(sourceNames: Set<String>) {
		settings.exploreFeedSources = sourceNames
		feedState.value = ExploreFeedState()
		refreshFeed()
	}

	fun refreshFeed() {
		if (feedState.value.isLoading) {
			return
		}
		feedState.value = feedState.value.copy(
			items = emptyList(),
			sourceCount = 0,
			isLoading = true,
			hasLoaded = false,
		)
		launchJob(Dispatchers.IO) {
			try {
				val enabledSources = sourcesRepository.getEnabledSources()
				val selectedNames = if (settings.isExploreFeedSourcesConfigured) {
					settings.exploreFeedSources
				} else {
					getDefaultFeedSourceNames(enabledSources)
				}
				val selectedSources = enabledSources
					.filter { it.name in selectedNames }
					.shuffled()
				if (selectedSources.isEmpty()) {
					feedState.value = ExploreFeedState(hasLoaded = true)
					return@launchJob
				}
				val semaphore = Semaphore(FEED_MAX_CONCURRENT_REQUESTS)
				val results = coroutineScope {
					selectedSources.map { source ->
						async {
							semaphore.withPermit {
								runCatchingCancellable {
									exploreRepository.findRandomManga(source, tagsLimit = 8)
								}.onFailure { error ->
									error.printStackTraceDebug()
								}.map { manga ->
									ExploreFeedItem(
										source = source as? MangaSourceInfo
											?: MangaSourceInfo(source, isEnabled = true, isPinned = false),
										manga = manga,
									)
								}
							}
						}
					}.awaitAll()
				}
				feedState.value = ExploreFeedState(
					items = results.mapNotNull { it.getOrNull() },
					sourceCount = selectedSources.size,
					hasLoaded = true,
				)
				if (results.all { it.isFailure }) {
					val error = results.firstNotNullOfOrNull { it.exceptionOrNull() }
						?: NoSuchElementException("No manga could be loaded from selected sources")
					errorEvent.call(error)
				}
			} finally {
				if (feedState.value.isLoading) {
					feedState.value = feedState.value.copy(isLoading = false, hasLoaded = true)
				}
			}
		}
	}

	fun disableSources(sources: Collection<MangaSource>) {
		launchJob(Dispatchers.Default) {
			val rollback = sourcesRepository.setSourcesEnabled(sources, isEnabled = false)
			val message = if (sources.size == 1) R.string.source_disabled else R.string.sources_disabled
			onActionDone.call(ReversibleAction(message, rollback))
		}
	}

	fun requestPinShortcut(source: MangaSource) {
		launchLoadingJob(Dispatchers.Default) {
			shortcutManager.requestPinShortcut(source)
		}
	}

	fun setSourcesPinned(sources: Collection<MangaSource>, isPinned: Boolean) {
		launchJob(Dispatchers.Default) {
			sourcesRepository.setIsPinned(sources, isPinned)
			val message = if (sources.size == 1) {
				if (isPinned) R.string.source_pinned else R.string.source_unpinned
			} else {
				if (isPinned) R.string.sources_pinned else R.string.sources_unpinned
			}
			onActionDone.call(ReversibleAction(message, null))
		}
	}

	fun respondSuggestionTip(isAccepted: Boolean) {
		settings.isSuggestionsEnabled = isAccepted
		settings.closeTip(TIP_SUGGESTIONS)
	}

	fun sourcesSnapshot(ids: LongSet): List<MangaSourceInfo> {
		return content.value.mapNotNull {
			(it as? MangaSourceItem)?.takeIf { x -> x.id in ids }?.source
		}
	}

	private fun createContentFlow() = combine(
		sourcesRepository.observeEnabledSources(),
		getSuggestionFlow(),
		isGrid,
		isRandomLoading,
		isAllSourcesEnabled,
		sourcesRepository.observeHasNewSourcesForBadge(),
		feedUiState,
	) { content, suggestions, grid, randomLoading, allSourcesEnabled, newSources, feed ->
		buildList(
			content,
			suggestions,
			grid,
			randomLoading,
			allSourcesEnabled,
			newSources,
			feed.isFeedMode,
			feed.feed,
		)
	}.withErrorHandling()

	private fun buildList(
		sources: List<MangaSourceInfo>,
		recommendation: List<Manga>,
		isGrid: Boolean,
		randomLoading: Boolean,
		allSourcesEnabled: Boolean,
		hasNewSources: Boolean,
		isFeedMode: Boolean,
		feed: ExploreFeedState,
	): List<ListModel> {
		val result = ArrayList<ListModel>(sources.size + 3)
		result += ExploreButtons(randomLoading, isFeedMode)
		if (isFeedMode) {
			result += ExploreFeedHeader(
				sourceCount = feed.sourceCount,
				mangaCount = feed.items.size,
				isLoading = feed.isLoading,
			)
			if (feed.items.isNotEmpty()) {
				result.addAll(feed.items)
			} else if (feed.isLoading) {
				result += LoadingState
			} else {
				result += EmptyHint(
					icon = R.drawable.ic_empty_common,
					textPrimary = R.string.explore_feed_empty,
					textSecondary = R.string.explore_feed_empty_text,
					actionStringRes = R.string.explore_feed_choose_sites,
				)
			}
			return result
		}
		if (recommendation.isNotEmpty()) {
			result += ListHeader(R.string.suggestions, R.string.more, R.id.nav_suggestions)
			result += RecommendationsItem(recommendation.toRecommendationList())
		}
		if (sources.isNotEmpty()) {
			result += ListHeader(
				textRes = R.string.remote_sources,
				buttonTextRes = if (allSourcesEnabled) R.string.manage else R.string.catalog,
				badge = if (!allSourcesEnabled && hasNewSources) "" else null,
			)
			sources.mapTo(result) { MangaSourceItem(it, isGrid) }
		} else {
			result += EmptyHint(
				icon = R.drawable.ic_empty_common,
				textPrimary = R.string.no_manga_sources,
				textSecondary = R.string.no_manga_sources_text,
				actionStringRes = R.string.catalog,
			)
		}
		return result
	}

	private fun getLoadingStateList() = listOf(
		ExploreButtons(isRandomLoading.value, _isFeedMode.value),
		LoadingState,
	)

	private fun getSuggestionFlow() = isSuggestionsEnabled.mapLatest { isEnabled ->
		if (isEnabled) {
			runCatchingCancellable {
				suggestionRepository.getRandomList(SUGGESTIONS_COUNT)
			}.getOrDefault(emptyList())
		} else {
			emptyList()
		}
	}

	private suspend fun getDefaultFeedSourceNames(enabledSources: List<MangaSource>): Set<String> {
		val enabledNames = enabledSources.mapTo(HashSet()) { it.name }
		val pinnedNames = sourcesRepository.getPinnedSources()
			.mapTo(HashSet()) { it.name }
			.intersect(enabledNames)
		if (pinnedNames.isNotEmpty()) {
			return pinnedNames
		}
		val recentNames = sourcesRepository.getTopSources(FEED_DEFAULT_SOURCE_COUNT)
			.mapTo(HashSet()) { it.name }
			.intersect(enabledNames)
		return recentNames.ifEmpty {
			enabledSources.take(FEED_DEFAULT_SOURCE_COUNT).mapTo(LinkedHashSet()) { it.name }
		}
	}

	private fun List<Manga>.toRecommendationList() = map { manga ->
		MangaCompactListModel(
			manga = manga,
			override = null,
			subtitle = manga.tags.joinToString { it.title },
			counter = 0,
		)
	}

	companion object {

		private const val TIP_SUGGESTIONS = "suggestions"
		private const val SUGGESTIONS_COUNT = 8
		private const val FEED_MAX_CONCURRENT_REQUESTS = 3
		private const val FEED_DEFAULT_SOURCE_COUNT = 8
	}

	private data class ExploreFeedState(
		val items: List<ExploreFeedItem> = emptyList(),
		val sourceCount: Int = 0,
		val isLoading: Boolean = false,
		val hasLoaded: Boolean = false,
	)

	private data class ExploreFeedUiState(
		val isFeedMode: Boolean,
		val feed: ExploreFeedState,
	)
}
