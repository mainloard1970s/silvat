package com.nexus.core.models

/**
 * Describes whether an operation is supported for one item.
 *
 * [SUPPORTED] does not guarantee success: permissions and I/O can still fail.
 * [TEMPORARILY_UNAVAILABLE] is distinct from [UNSUPPORTED], and [UNKNOWN] means the provider
 * could not determine the capability rather than inventing a default.
 */
enum class CapabilityState {
    SUPPORTED,
    TEMPORARILY_UNAVAILABLE,
    UNSUPPORTED,
    UNKNOWN,
}

data class FileCapabilities(
    val read: CapabilityState = CapabilityState.UNKNOWN,
    val write: CapabilityState = CapabilityState.UNKNOWN,
    val rename: CapabilityState = CapabilityState.UNKNOWN,
    val delete: CapabilityState = CapabilityState.UNKNOWN,
)
