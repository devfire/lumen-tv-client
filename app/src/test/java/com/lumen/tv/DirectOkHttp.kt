package com.lumen.tv

import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import okhttp3.Dispatcher
import okhttp3.OkHttpClient

/**
 * Same-thread [OkHttpClient] for deterministic `StandardTestDispatcher` ViewModel tests:
 * `call.enqueue` runs immediately on the caller thread so `runCurrent()` observes the
 * completed MockWebServer response without real-time sleeps or polling.
 */
internal fun directOkHttpClient(builder: OkHttpClient.Builder = OkHttpClient.Builder()): OkHttpClient =
    builder.dispatcher(Dispatcher(DirectExecutorService)).build()

private object DirectExecutorService : AbstractExecutorService() {
    override fun shutdown() {}
    override fun shutdownNow(): List<Runnable> = emptyList()
    override fun isShutdown(): Boolean = false
    override fun isTerminated(): Boolean = false
    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
    override fun execute(command: Runnable) = command.run()
}
