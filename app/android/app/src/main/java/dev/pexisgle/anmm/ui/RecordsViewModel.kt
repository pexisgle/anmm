package dev.pexisgle.anmm.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.cachedIn
import dev.pexisgle.anmm.data.LocalDao
import dev.pexisgle.anmm.data.recordPager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest

data class RecordQuery(val filter: Int = 0, val search: String = "", val reportDate: String? = null)

@OptIn(ExperimentalCoroutinesApi::class)
class RecordsViewModel(
    dao: LocalDao,
    kind: String,
    deviceId: String,
    initialQuery: RecordQuery,
) : ViewModel() {
    val query = MutableStateFlow(initialQuery)
    val records =
        query
            .flatMapLatest { criteria ->
                dao.recordPager(
                        kind,
                        deviceId,
                        criteria.filter,
                        criteria.search,
                        criteria.reportDate,
                    )
                    .flow
            }
            .cachedIn(viewModelScope)
}
