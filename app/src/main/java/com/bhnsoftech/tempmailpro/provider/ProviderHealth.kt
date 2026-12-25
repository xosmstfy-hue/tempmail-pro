package com.bhnsoftech.tempmailpro.provider

/** The three states the provider status screen shows. */
enum class ProviderHealth {
    WORKING,
    SLOW,
    DOWN,
    UNKNOWN,
    ;

    companion object {
        fun from(status: String?): ProviderHealth =
            when (status?.trim()?.lowercase()) {
                "healthy", "working", "active" -> WORKING
                "slow", "degraded" -> SLOW
                "unhealthy", "error", "down", "unavailable", "disabled" -> DOWN
                else -> UNKNOWN
            }
    }
}
