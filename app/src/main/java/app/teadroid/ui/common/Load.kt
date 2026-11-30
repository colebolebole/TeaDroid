package app.teadroid.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.teadroid.data.CacheOnly
import app.teadroid.data.ListResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A single loadable value with loading / error state.
 *
 * [start] paints the last cached value immediately (if any) and then refreshes from the network;
 * [load] always goes straight to the network (retry, pull-to-refresh, after edits).
 */
class Single<T>(
    private val scope: CoroutineScope,
    private val onValue: ((T) -> Unit)? = null,
    private val fetch: suspend () -> T,
) {
    var value by mutableStateOf<T?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    private var gen = 0
    private var started = false

    fun start() {
        started = true
        run(useCache = true)
    }

    fun load() {
        started = true
        run(useCache = false)
    }

    private fun run(useCache: Boolean) {
        val g = ++gen
        scope.launch {
            loading = true
            error = null
            try {
                if (useCache && value == null) {
                    val cached = try {
                        withContext(CacheOnly()) { fetch() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (cached != null && g == gen && value == null) {
                        value = cached
                        onValue?.invoke(cached)
                    }
                }
                val v = fetch()
                if (g == gen) {
                    value = v
                    onValue?.invoke(v)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep showing cached data if the refresh fails.
                if (g == gen && value == null) error = e.message ?: "Something went wrong"
            } finally {
                if (g == gen) loading = false
            }
        }
    }

    fun ensureLoaded() {
        if (!started && value == null && !loading) start()
    }

    /** Replaces the cached value locally (e.g. after an optimistic update). */
    fun set(v: T?) {
        value = v
    }
}

/** A paginated list: first page, load-more, refresh. See [Single] for [start] vs [refresh]. */
class Paged<T>(
    private val scope: CoroutineScope,
    private val pageSize: Int = 30,
    private val fetch: suspend (page: Int, limit: Int) -> ListResult<T>,
) {
    var items by mutableStateOf<List<T>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var loadingMore by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var endReached by mutableStateOf(false)
        private set
    var loaded by mutableStateOf(false)
        private set
    var total by mutableStateOf<Int?>(null)
        private set

    private var page = 1
    private var gen = 0
    private var started = false

    fun start() {
        started = true
        run(useCache = true)
    }

    fun refresh() {
        started = true
        run(useCache = false)
    }

    private fun run(useCache: Boolean) {
        val g = ++gen
        scope.launch {
            loading = true
            loadingMore = false
            error = null
            try {
                if (useCache && !loaded) {
                    val cached = try {
                        withContext(CacheOnly()) { fetch(1, pageSize) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (cached != null && g == gen && !loaded) {
                        items = cached.items
                        total = cached.total
                        page = 1
                        endReached = cached.items.size < pageSize
                        loaded = true
                    }
                }
                val r = fetch(1, pageSize)
                if (g == gen) {
                    items = r.items
                    total = r.total
                    page = 1
                    endReached = r.items.size < pageSize
                    loaded = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (g == gen && !loaded) error = e.message ?: "Something went wrong"
            } finally {
                if (g == gen) loading = false
            }
        }
    }

    fun loadMore() {
        if (!loaded || loading || loadingMore || endReached) return
        val g = gen
        scope.launch {
            loadingMore = true
            error = null
            try {
                val r = fetch(page + 1, pageSize)
                if (g == gen) {
                    items = items + r.items
                    page += 1
                    endReached = r.items.size < pageSize
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (g == gen) error = e.message ?: "Something went wrong"
            } finally {
                if (g == gen) loadingMore = false
            }
        }
    }

    fun ensureLoaded() {
        if (!started && !loaded && !loading) start()
    }
}

/** ViewModel factory that exposes the nav-entry arguments through a [SavedStateHandle]. */
@Composable
inline fun <reified VM : ViewModel> navViewModel(
    key: String? = null,
    crossinline create: (SavedStateHandle) -> VM,
): VM = viewModel(
    key = key,
    factory = viewModelFactory { initializer { create(createSavedStateHandle()) } },
)
