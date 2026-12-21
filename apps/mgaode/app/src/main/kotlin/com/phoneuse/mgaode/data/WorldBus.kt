package com.phoneuse.mgaode.data

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * DMW C1 adaptation (see ADAPTATION.md): process-local signal bumped whenever
 * the world state in sqlite changes via RESET, so visible screens can re-read
 * the database without an app restart.
 */
object WorldBus {
    val version = MutableStateFlow(0)

    fun bump() {
        version.value = version.value + 1
    }
}
