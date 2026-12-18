package org.osnative.agent.systemtools

import org.osnative.agent.broker.Backend

class OSSystemAccessException(
    val status: String,
    val code: String,
    override val message: String,
    val backend: Backend = Backend.OS_NATIVE_SYSTEM_API,
) : RuntimeException(message)
