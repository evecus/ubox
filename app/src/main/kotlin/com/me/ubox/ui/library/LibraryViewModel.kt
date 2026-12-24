package com.me.ubox.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.me.ubox.data.DoubanLibrary
import com.me.ubox.data.VodItem
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 片库页状态: 5 个分类 Tab + 最热/最新/高分 + 类型/地区/年份筛选 + 分页. */
class LibraryViewModel : ViewModel() {

    private val _channel = MutableStateFlow(DoubanLibrary.CHANNELS.first().id)
    val channel: StateFlow<String> = _channel.asStateFlow()

    private val _sort = MutableStateFlow(DoubanLibrary.Sort.HOT)
    val sort: StateFlow<DoubanLibrary.Sort> = _sort.asStateFlow()

    private val _genre = MutableStateFlow("")
    val genre: StateFlow<String> = _genre.asStateFlow()

    private val _region = MutableStateFlow("")
    val region: StateFlow<String> = _region.asStateFlow()

    private val _year = MutableStateFlow("")
    val year: StateFlow<String> = _year.asStateFlow()

    private val _items = MutableStateFlow<List<VodItem>>(emptyList())
    val items: StateFlow<List<VodItem>> = _items.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _loadingMore = MutableStateFlow(false)
    val loadingMore: StateFlow<Boolean> = _loadingMore.asStateFlow()

    private val _error = MutableStateFlow("")
    val error: StateFlow<String> = _error.asStateFlow()

    private val _hasMore = MutableStateFlow(false)
    val hasMore: StateFlow<Boolean> = _hasMore.asStateFlow()

    private var pageJob: Job? = null
    private var moreJob: Job? = null
    private var nextOffset = 0

    private fun query(): DoubanLibrary.Query = DoubanLibrary.Query(
        channel = _channel.value,
        sort = _sort.value,
        genre = _genre.value,
        region = _region.value,
        year = _year.value,
    )

    init {
        reload()
    }

    fun selectChannel(id: String) {
        if (id == _channel.value) return
        _channel.value = id
        _genre.value = ""
        _region.value = ""
        _year.value = ""
        reload()
    }

    fun selectSort(sort: DoubanLibrary.Sort) {
        if (sort == _sort.value) return
        _sort.value = sort
        reload()
    }

    fun selectGenre(v: String) {
        if (v == _genre.value) return
        _genre.value = v
        reload()
    }

    fun selectRegion(v: String) {
        if (v == _region.value) return
        _region.value = v
        reload()
    }

    fun selectYear(v: String) {
        if (v == _year.value) return
        _year.value = v
        reload()
    }

    /** 清空三项筛选 (平板/TV 筛选工具栏入口). */
    fun clearFilters() {
        if (_genre.value.isEmpty() && _region.value.isEmpty() && _year.value.isEmpty()) return
        _genre.value = ""
        _region.value = ""
        _year.value = ""
        reload()
    }

    fun reload() {
        pageJob?.cancel()
        moreJob?.cancel()
        nextOffset = 0
        pageJob = viewModelScope.launch {
            _loading.value = true
            _loadingMore.value = false
            _error.value = ""
            _hasMore.value = false
            if (_items.value.isNotEmpty()) _items.value = emptyList()
            try {
                val page = DoubanLibrary.fetch(query(), 0)
                _items.value = page.items
                nextOffset = DoubanLibrary.PAGE_SIZE
                _hasMore.value = page.hasMore
                if (page.items.isEmpty()) _error.value = "暂无数据，请调整筛选或重试"
            } catch (_: Exception) {
                _error.value = "加载失败，请检查网络后重试"
            } finally {
                _loading.value = false
            }
        }
    }

    fun loadMore() {
        if (_loading.value || _loadingMore.value || !_hasMore.value) return
        val offset = nextOffset
        moreJob = viewModelScope.launch {
            _loadingMore.value = true
            try {
                val page = DoubanLibrary.fetch(query(), offset)
                if (page.items.isNotEmpty()) _items.value = _items.value + page.items
                nextOffset += DoubanLibrary.PAGE_SIZE
                _hasMore.value = page.hasMore && page.items.isNotEmpty()
            } catch (_: Exception) {
                // 翻页失败保留已有列表, 不打断浏览
            } finally {
                _loadingMore.value = false
            }
        }
    }
}
