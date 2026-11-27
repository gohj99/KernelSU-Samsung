package me.weishu.kernelsu.ui.viewmodel

import android.content.pm.ApplicationInfo
import android.util.Log
import android.util.LruCache
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import me.weishu.kernelsu.Natives
import me.weishu.kernelsu.data.repository.SettingsRepository
import me.weishu.kernelsu.data.repository.SettingsRepositoryImpl
import me.weishu.kernelsu.data.repository.SuperUserRepository
import me.weishu.kernelsu.data.repository.SuperUserRepositoryImpl
import me.weishu.kernelsu.ksuApp
import me.weishu.kernelsu.ui.component.SearchStatus
import me.weishu.kernelsu.ui.screen.superuser.GroupedApps
import me.weishu.kernelsu.ui.screen.superuser.SuperUserUiState
import me.weishu.kernelsu.ui.util.AppIconCache
import me.weishu.kernelsu.ui.util.PinyinUtil
import me.weishu.kernelsu.ui.util.ownerNameForUid
import me.weishu.kernelsu.ui.util.pickPrimary
import java.text.Collator
import java.util.Locale

internal const val RECENTLY_INSTALLED_WINDOW_MILLIS = 60 * 60 * 1000L

enum class AppSortType {
    NAME, PACKAGE_NAME, INSTALL_TIME, UPDATE_TIME;

    companion object {
        fun fromOrdinal(ordinal: Int): AppSortType =
            entries.getOrElse(ordinal) { NAME }
    }
}

data class AppSortConfig(
    val sortType: AppSortType = AppSortType.NAME,
    val reversed: Boolean = false,
) {
    fun toInt(): Int = sortType.ordinal * 2 + if (reversed) 1 else 0

    fun withType(type: AppSortType): AppSortConfig = copy(sortType = type)
    fun toggleReversed(): AppSortConfig = copy(reversed = !reversed)

    companion object {
        fun fromInt(value: Int): AppSortConfig = AppSortConfig(
            sortType = AppSortType.fromOrdinal(value / 2),
            reversed = value % 2 != 0,
        )
    }
}

internal fun buildRecentlyInstalledGroups(
    groups: List<GroupedApps>,
    nowMillis: Long = System.currentTimeMillis(),
): List<GroupedApps> {
    val cutoffMillis = nowMillis - RECENTLY_INSTALLED_WINDOW_MILLIS
    val collator = Collator.getInstance(Locale.getDefault())

    return groups.mapNotNull { group ->
        val latestInstallTime = group.apps.maxOfOrNull { it.packageInfo.firstInstallTime } ?: return@mapNotNull null
        if (latestInstallTime < cutoffMillis) {
            null
        } else {
            group to latestInstallTime
        }
    }.sortedWith(
        compareByDescending<Pair<GroupedApps, Long>> { it.second }
            .thenBy(collator) { it.first.primary.label }
    ).map { it.first }
}

class SuperUserViewModel(
    private val repo: SuperUserRepository = SuperUserRepositoryImpl(),
    private val settingsRepo: SettingsRepository = SettingsRepositoryImpl()
) : ViewModel() {

    companion object {
        private const val TAG = "SuperUserViewModel"
        private const val DETAILS_BATCH_SIZE = 16

        private val appsLock = Any()
        private var cachedApps: List<AppInfo> = emptyList()
        private val groupedAppsLock = Any()
        private var cachedGroupedApps: List<GroupedApps> = emptyList()

        val apps: List<AppInfo>
            get() = synchronized(appsLock) { cachedApps }

        internal suspend fun loadAppsForWebUi() {
            if (apps.isNotEmpty()) return
            val repo = SuperUserRepositoryImpl()
            repo.getAppList().onSuccess { (packages, _) ->
                val loaded = withContext(Dispatchers.IO) {
                    packages.map {
                        ensureActive()
                        repo.loadAppDetails(it)
                    }
                }
                synchronized(appsLock) {
                    if (cachedApps.isEmpty()) cachedApps = loaded
                }
            }.onFailure { Log.e(TAG, "Failed to load packages for WebUI", it) }
        }

        @JvmStatic
        fun getGroupedApp(uid: Int): GroupedApps? {
            return synchronized(groupedAppsLock) { cachedGroupedApps.find { it.uid == uid } }
        }
    }

    typealias AppInfo = me.weishu.kernelsu.data.model.AppInfo

    private val _uiState = MutableStateFlow(SuperUserUiState())
    val uiState: StateFlow<SuperUserUiState> = _uiState.asStateFlow()

    private val refreshMutex = Mutex()
    private val listMutex = Mutex()
    private val searchQuery = MutableStateFlow("")
    private val pinyinCache = LruCache<String, String>(2048)
    private val visibleUids = MutableStateFlow(emptyList<Int>())
    private val iconSize = MutableStateFlow(0)
    private val iconGroups = MutableStateFlow(emptyList<GroupedApps>())
    private var allGroups = emptyList<GroupedApps>()
    private var mainListUids = emptyList<Int>()
    private var searchListUids = emptyList<Int>()
    @Volatile private var requestedUid: Int? = null
    private var loadedApps = emptyList<AppInfo>()
    var isNeedRefresh = false
        private set

    init {
        viewModelScope.launchSearchQueryCollector(searchQuery, ::applySearchText)
        viewModelScope.launch {
            combine(iconSize, iconGroups, ::Pair).collectLatest { (size, groups) ->
                if (size > 0) preloadIcons(groups, size)
            }
        }
    }

    fun setIconSize(size: Int) {
        iconSize.value = size
    }

    fun setVisibleGroups(uids: List<Int>, search: Boolean) {
        if (search) searchListUids = uids else mainListUids = uids
        visibleUids.value = searchListUids.ifEmpty { mainListUids }
    }

    suspend fun awaitAppDetails(uid: Int): Boolean {
        requestedUid = uid
        try {
            val state = uiState.first { state ->
                (!state.isRefreshing && !state.isLoadingAppDetails) ||
                    state.groupedApps.any { it.uid == uid && it.detailsLoaded }
            }
            return state.groupedApps.any { it.uid == uid && it.detailsLoaded }
        } finally {
            if (requestedUid == uid) requestedUid = null
        }
    }

    fun markNeedRefresh() {
        isNeedRefresh = true
    }

    fun initializePreferences() {
        _uiState.update {
            it.copy(
                showSystemApps = settingsRepo.superuserShowSystemApps,
                showOnlyPrimaryUserApps = settingsRepo.superuserShowOnlyPrimaryUserApps,
                sortConfig = AppSortConfig.fromInt(settingsRepo.superuserSortOption),
            )
        }
    }

    fun updateSortConfig(config: AppSortConfig): Job {
        settingsRepo.superuserSortOption = config.toInt()
        _uiState.update { it.copy(sortConfig = config) }
        return refilterVisibleApps()
    }

    private fun refilterVisibleApps(): Job = viewModelScope.launch {
        listMutex.withLock {
            updateVisibleApps()
        }
    }

    fun toggleShowSystemApps(): Job {
        val newValue = !_uiState.value.showSystemApps
        settingsRepo.superuserShowSystemApps = newValue
        _uiState.update { it.copy(showSystemApps = newValue) }
        return refilterVisibleApps()
    }

    fun toggleShowOnlyPrimaryUserApps(): Job {
        val newValue = !_uiState.value.showOnlyPrimaryUserApps
        settingsRepo.superuserShowOnlyPrimaryUserApps = newValue
        _uiState.update { it.copy(showOnlyPrimaryUserApps = newValue) }
        return refilterVisibleApps()
    }

    fun updateSearchStatus(status: SearchStatus) {
        val previous = _uiState.value.searchStatus
        _uiState.update { it.copy(searchStatus = status) }
        if (previous.searchText != status.searchText) {
            searchQuery.value = status.searchText
        }
    }

    fun updateSearchText(text: String) {
        updateSearchStatus(_uiState.value.searchStatus.copy(searchText = text))
    }

    private fun filterSearchResults(groups: List<GroupedApps>, text: String): List<GroupedApps> {
        if (text.isEmpty()) return emptyList()

        return groups.mapNotNull { group ->
            val matchedIdentifiers = group.apps.filter {
                it.label.contains(text, true) ||
                        it.displayIdentifier.contains(text, true) ||
                        pinyinForLabel(it.label).contains(text, true)
            }.mapTo(linkedSetOf()) { it.displayIdentifier }

            if (matchedIdentifiers.isEmpty()) {
                null
            } else {
                val sortedApps = group.apps.sortedWith(
                    compareByDescending { it.displayIdentifier in matchedIdentifiers }
                )
                group.copy(
                    apps = sortedApps,
                    matchedIdentifiers = matchedIdentifiers,
                )
            }
        }
    }

    private fun pinyinForLabel(label: String): String =
        pinyinCache.get(label) ?: PinyinUtil.toPinyin(label).also { pinyinCache.put(label, it) }

    private suspend fun applySearchText(text: String) {
        _uiState.update {
            it.copy(
                searchStatus = it.searchStatus.copy(
                    resultStatus = searchLoadingStatusFor(text)
                )
            )
        }

        if (text.isEmpty()) {
            _uiState.update { state ->
                state.copy(
                    searchResults = emptyList(),
                    searchStatus = state.searchStatus.copy(resultStatus = SearchStatus.ResultStatus.DEFAULT)
                )
            }
            return
        }

        listMutex.withLock {
            val state = _uiState.value
            val result = withContext(Dispatchers.Default) {
                filterSearchResults(state.groupedApps, text)
            }
            _uiState.update {
                if (it.searchStatus.searchText != text) it else it.copy(
                    searchResults = result,
                    searchStatus = it.searchStatus.copy(
                        resultStatus = resultStatus(text, result, it.isRefreshing || it.isLoadingAppDetails)
                    )
                )
            }
        }
    }

    private fun updateCachedGroupedApps(grouped: List<GroupedApps>) {
        synchronized(groupedAppsLock) {
            cachedGroupedApps = grouped
        }
    }

    private fun resultStatus(text: String, results: List<GroupedApps>, loading: Boolean) =
        if (loading && results.isEmpty()) searchLoadingStatusFor(text)
        else searchResultStatusFor(text, results.isEmpty())

    // Call under listMutex so search, filter changes and detail batches publish in order.
    private suspend fun updateVisibleApps(resort: Boolean = true, finishLoading: Boolean = false) {
        while (true) {
            val state = _uiState.value
            val searchText = state.searchStatus.searchText
            val (sorted, searchResults, recentlyInstalledResults) = withContext(Dispatchers.Default) {
                val visible = allGroups.mapNotNull { group ->
                    val apps = group.apps.filter { isVisible(it, state) }
                    when {
                        apps.isEmpty() -> null
                        apps.size == group.apps.size -> group
                        else -> group.copy(
                            apps = apps,
                            primary = pickPrimary(apps),
                            anyAllowSu = apps.any { it.allowSu },
                            anyCustom = apps.any { it.hasCustomProfile },
                        )
                    }
                }
                val groups = if (resort) sortGroups(visible, state.sortConfig) else {
                    val byUid = visible.associateBy { it.uid }
                    val existingUids = state.groupedApps.mapTo(hashSetOf()) { it.uid }
                    state.groupedApps.mapNotNull { byUid[it.uid] } + visible.filter { it.uid !in existingUids }
                }
                Triple(groups, filterSearchResults(groups, searchText), buildRecentlyInstalledGroups(groups))
            }
            val current = _uiState.value
            if (current.sortConfig != state.sortConfig ||
                current.showSystemApps != state.showSystemApps ||
                current.showOnlyPrimaryUserApps != state.showOnlyPrimaryUserApps ||
                current.searchStatus.searchText != searchText
            ) continue

            _uiState.update {
                val loadingDetails = it.isLoadingAppDetails && !finishLoading
                it.copy(
                    groupedApps = sorted,
                    recentlyInstalledResults = recentlyInstalledResults,
                    searchResults = searchResults,
                    isLoadingAppDetails = loadingDetails,
                    searchStatus = it.searchStatus.copy(
                        resultStatus = resultStatus(searchText, searchResults, it.isRefreshing || loadingDetails)
                    )
                )
            }
            return
        }
    }

    private fun isVisible(app: AppInfo, state: SuperUserUiState): Boolean {
        if (app.packageName == ksuApp.packageName) return false
        if (app.isWebViewZygote || app.allowSu || app.hasCustomProfile) return true
        val userFilter = !state.showOnlyPrimaryUserApps || app.uid / 100000 == 0
        val isSystemApp = app.packageInfo.applicationInfo!!.flags and ApplicationInfo.FLAG_SYSTEM != 0
        return userFilter && (app.uid == 2000 || state.showSystemApps || !isSystemApp)
    }

    private fun groupComparator() = compareBy<AppInfo> {
        when {
            it.allowSu -> 0
            it.hasCustomProfile -> 1
            else -> 2
        }
    }.thenBy(Collator.getInstance(Locale.getDefault())) { it.label }

    private fun buildGroup(
        uid: Int,
        apps: List<AppInfo>,
        comparator: Comparator<AppInfo>,
        detailsLoaded: Boolean = true,
    ): GroupedApps {
        val sorted = apps.sortedWith(comparator)
        return GroupedApps(
            uid = uid,
            apps = sorted,
            primary = pickPrimary(sorted),
            anyAllowSu = sorted.any { it.allowSu },
            anyCustom = sorted.any { it.hasCustomProfile },
            shouldUmount = detailsLoaded && Natives.uidShouldUmount(uid),
            ownerName = if (detailsLoaded && sorted.size > 1) ownerNameForUid(uid, sorted) else null,
            detailsLoaded = detailsLoaded,
        )
    }

    private suspend fun preloadIcons(groups: List<GroupedApps>, size: Int) {
        if (groups.isEmpty()) return
        val pending = groups.associateTo(linkedMapOf()) { group ->
            group.uid to ArrayDeque(listOf(group.primary) + group.apps.filter { it != group.primary })
        }
        waitForVisibleGroups()
        while (pending.isNotEmpty()) {
            val uid = visibleUids.value.firstOrNull { it in pending } ?: pending.keys.first()
            val queue = pending.getValue(uid)
            val app = queue.removeFirst()
            if (queue.isEmpty()) pending.remove(uid)
            val info = app.packageInfo.applicationInfo ?: continue
            AppIconCache.loadIcon(ksuApp, info, size)
            yield()
        }
    }

    private suspend fun waitForVisibleGroups() {
        if (iconSize.value > 0 && visibleUids.value.isEmpty()) {
            withTimeoutOrNull(150L) {
                visibleUids.first { it.isNotEmpty() }
            }
        }
    }

    private suspend fun publishGroups(
        groups: List<GroupedApps>,
        resort: Boolean,
        finishLoading: Boolean = false,
    ) = listMutex.withLock {
        allGroups = groups
        updateCachedGroupedApps(groups.filter { it.detailsLoaded })
        updateVisibleApps(resort = resort, finishLoading = finishLoading)
    }

    private suspend fun loadDetails(groups: List<GroupedApps>): List<GroupedApps> {
        val pending = groups.associateByTo(linkedMapOf()) { it.uid }
        val resolved = groups.associateByTo(linkedMapOf()) { it.uid }
        waitForVisibleGroups()
        while (pending.isNotEmpty()) {
            val firstRows = _uiState.value.groupedApps.take(DETAILS_BATCH_SIZE).map { it.uid }
            val details = withContext(Dispatchers.IO) {
                val comparator = groupComparator()
                List(minOf(pending.size, DETAILS_BATCH_SIZE)) {
                    val uid = requestedUid?.takeIf(pending::containsKey)
                        ?: visibleUids.value.firstOrNull(pending::containsKey)
                        ?: firstRows.firstOrNull(pending::containsKey)
                        ?: pending.keys.first()
                    val group = checkNotNull(pending.remove(uid))
                    val apps = group.apps.map { app ->
                        ensureActive()
                        repo.loadAppDetails(app)
                    }
                    buildGroup(group.uid, apps, comparator)
                }
            }
            for (group in details) {
                resolved[group.uid] = group
            }
            if (pending.isNotEmpty()) publishGroups(resolved.values.toList(), resort = false)
        }
        return resolved.values.toList()
    }

    private fun groupRank(group: GroupedApps): Int = when {
        group.anyAllowSu -> 0
        group.anyCustom -> 1
        group.apps.size > 1 -> 2
        else -> 3
    }

    private fun sortGroups(groups: List<GroupedApps>, config: AppSortConfig): List<GroupedApps> {
        val collator = Collator.getInstance(Locale.getDefault())
        val base: Comparator<GroupedApps> = when (config.sortType) {
            AppSortType.PACKAGE_NAME -> compareBy { it.primary.displayIdentifier }
            AppSortType.INSTALL_TIME -> compareBy { it.primary.packageInfo.firstInstallTime }
            AppSortType.UPDATE_TIME -> compareBy { it.primary.packageInfo.lastUpdateTime }
            AppSortType.NAME -> Comparator { a, b -> collator.compare(a.primary.label, b.primary.label) }
        }
        val secondary = if (config.reversed) base.reversed() else base

        return groups.sortedWith(Comparator { a, b ->
            val ra = groupRank(a)
            val rb = groupRank(b)
            if (ra != rb) ra - rb else secondary.compare(a, b)
        })
    }

    private suspend fun fetchAppList() {
        _uiState.update { it.copy(isRefreshing = true, error = null) }
        try {
            val (packages, ids) = repo.getAppList().getOrThrow()
            val groups = withContext(Dispatchers.Default) {
                val comparator = groupComparator()
                packages.groupBy { it.uid }.map { (uid, apps) ->
                    buildGroup(uid, apps, comparator, detailsLoaded = false)
                }
            }
            publishGroups(groups, resort = true)
            _uiState.update {
                it.copy(userIds = ids, isRefreshing = false, isLoadingAppDetails = true, hasLoaded = true)
            }
            iconGroups.value = groups
            val resolved = loadDetails(groups)
            val detailedApps = withContext(Dispatchers.Default) {
                val byPackageInfo = resolved.flatMap { it.apps }.associateBy { it.packageInfo }
                packages.map { byPackageInfo.getValue(it.packageInfo) }
            }
            synchronized(appsLock) { cachedApps = detailedApps }
            loadedApps = detailedApps
            publishGroups(resolved, resort = true, finishLoading = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "fetchAppList failed", e)
            _uiState.update {
                it.copy(
                    isRefreshing = false,
                    isLoadingAppDetails = false,
                    hasLoaded = true,
                    error = e,
                    searchStatus = it.searchStatus.copy(
                        resultStatus = resultStatus(it.searchStatus.searchText, it.searchResults, false)
                    )
                )
            }
        }
    }

    private suspend fun refreshAppList(resort: Boolean = true) {
        repo.refreshProfiles(loadedApps).onSuccess { updatedApps ->
            val groups = withContext(Dispatchers.IO) {
                val comparator = groupComparator()
                updatedApps.groupBy { it.uid }.map { (uid, apps) ->
                    buildGroup(uid, apps, comparator)
                }
            }
            synchronized(appsLock) { cachedApps = updatedApps }
            loadedApps = updatedApps
            publishGroups(groups, resort = resort)
        }.onFailure {
            Log.e(TAG, "Failed to refresh app profiles", it)
        }
    }

    fun loadAppList(force: Boolean = false, resort: Boolean = true): Job {
        return viewModelScope.launch {
            refreshMutex.withLock {
                isNeedRefresh = false
                if (force || loadedApps.isEmpty()) {
                    fetchAppList()
                } else {
                    refreshAppList(resort)
                }
            }
        }
    }

}
