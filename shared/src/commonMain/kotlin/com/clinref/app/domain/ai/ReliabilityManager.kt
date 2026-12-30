package com.clinref.app.domain.ai

import kotlinx.coroutines.withTimeout

class ReliabilityManager {

    suspend fun <T> runWithTimeout(
        timeoutMs: Long,
        block: suspend () -> T
    ): T = withTimeout(timeoutMs) { block() }

    fun getAgentTimeoutMs(provider: AiProvider): Long {
        return if (provider == AiProvider.OLLAMA) LOCAL_AGENT_TIMEOUT_MS else CLOUD_AGENT_TIMEOUT_MS
    }

    companion object {
        // Session watchdog for the planned pipeline (typically 2-3 LLM calls with
        // bounded transient retries plus streaming synthesis). Per-call HTTP socket
        // timeouts police dead connections; 600s leaves margin on slow mobile links
        // while still catching pathological hangs.
        const val CLOUD_AGENT_TIMEOUT_MS = 600_000L // 10 minutes session watchdog for Cloud LLMs
        const val LOCAL_AGENT_TIMEOUT_MS = 180_000L // 3 minutes session watchdog for Local Ollama
    }
}
