package dev.pexisgle.anmm.data

import androidx.paging.Pager
import androidx.paging.PagingConfig
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow

/** Time-dependent queries are refreshed at minute boundaries and on subscription. */
fun recordClock() = flow {
    while (true) {
        val now = System.currentTimeMillis()
        emit(now)
        delay(60_000 - now % 60_000)
    }
}

fun endOfToday(now: Long = System.currentTimeMillis()): Long =
    Instant.ofEpochMilli(now)
        .atZone(ZoneId.systemDefault())
        .toLocalDate()
        .plusDays(1)
        .atStartOfDay(ZoneId.systemDefault())
        .toInstant()
        .toEpochMilli() - 1

fun LocalDao.recordPager(
    kind: String,
    deviceId: String,
    filter: Int,
    search: String,
    reportDate: String?,
) =
    Pager(PagingConfig(pageSize = 40, enablePlaceholders = true)) {
        page(
            kind,
            deviceId,
            filter,
            if (search.isBlank()) "" else searchKey(search),
            reportDate,
        )
    }
