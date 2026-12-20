package com.dincer552.tvremote

/**
 * Pure connection decisions kept separate from Android/OkHttp so the retry policy
 * can be verified with local unit tests.
 */
internal object SamsungConnectionPolicy {
    const val WIFI_RESTORE_STABILIZATION_MS = 1_200L
    const val MAX_PAIRING_RETRIES = 5
    const val MAX_INITIAL_PAIRING_RETRIES = 3

    fun initialPairingRetryDelaySeconds(retryNumber: Int): Int? = when (retryNumber) {
        1 -> 2
        2 -> 4
        3 -> 8
        else -> null
    }

    fun shouldRetryPairingClose(tokenWasSent: Boolean, approvalWasPending: Boolean): Boolean =
        tokenWasSent && approvalWasPending

    fun pairingRetryDelaySeconds(retryNumber: Int): Int? = when (retryNumber) {
        1 -> 5
        2 -> 10
        3 -> 20
        4, 5 -> 30
        else -> null
    }
}
