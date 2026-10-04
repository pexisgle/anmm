package dev.pexisgle.anmm

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncRequestCoalescerTest {
    @Test fun requestsBeforeStartCoalesceAndHintsDuringWorkGetOneFollowUp()=runTest {
        var calls=0;val release=CompletableDeferred<Unit>()
        val requests=SyncRequestCoalescer(backgroundScope) { calls++;if(calls==1)release.await();true }
        val first=async { requests.run() };val before=async { requests.run() };runCurrent()
        assertEquals(1,calls)
        val during=(1..20).map { async { requests.run() } };runCurrent();release.complete(Unit);runCurrent()
        assertTrue(first.await());assertTrue(before.await());during.forEach { assertTrue(it.await()) };assertEquals(2,calls)
        val later=async { requests.run() };runCurrent();assertTrue(later.await());assertEquals(3,calls)
    }
    @Test fun cancellingOneWaiterDoesNotCancelDeliveryAndFailureCanBeRetried()=runTest {
        var calls=0;val release=CompletableDeferred<Unit>()
        val requests=SyncRequestCoalescer(backgroundScope) { calls++;if(calls==1)release.await();calls!=1 }
        val cancelled=async { requests.run() };runCurrent();cancelled.cancel();release.complete(Unit);runCurrent()
        assertEquals(1,calls)
        val retry=async { requests.run() };runCurrent();assertTrue(retry.await());assertEquals(2,calls)
    }
}
