package dev.pexisgle.anmm

import kotlinx.coroutines.*

/** One active sync plus one follow-up for hints arriving while it runs. */
internal class SyncRequestCoalescer(private val scope: CoroutineScope, private val work: suspend () -> Boolean) {
    private val gate=Any()
    private var active: Deferred<Boolean>?=null
    private var dirty=false
    suspend fun run(): Boolean {
        val task=synchronized(gate) {
            dirty=true
            active ?: scope.async(start=CoroutineStart.LAZY) {
                val self=currentCoroutineContext()[Job]
                try {
                    while(true) {
                        synchronized(gate) { dirty=false }
                        val result=work()
                        val again=synchronized(gate) {
                            if(result && dirty)true else { active=null; false }
                        }
                        if(!again)return@async result
                    }
                    @Suppress("UNREACHABLE_CODE") false
                } finally { synchronized(gate) { if(active===self)active=null } }
            }.also { active=it }
        }
        task.start()
        return task.await()
    }
}
