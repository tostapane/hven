// Runs suspending code in a test without a coroutines library.
package io.github.tostapane.hven

import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

// The scripted models and dialogs answer at once, so block never really waits.
fun <T> runNow(block: suspend () -> T): T {
    var result: Result<T>? = null
    block.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
    return checkNotNull(result) { "The test waited for something." }.getOrThrow()
}
