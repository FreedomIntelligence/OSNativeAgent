package com.phoneuse.mweibo.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * DMW C2 adaptation (see ADAPTATION.md): process-local signal bumped whenever
 * the world state in sqlite changes via RESET/INJECT, so visible screens can
 * re-read the database without an app restart.
 */
object WorldBus {
    val version = MutableStateFlow(0)

    fun bump() {
        version.update { it + 1 }
    }
}
