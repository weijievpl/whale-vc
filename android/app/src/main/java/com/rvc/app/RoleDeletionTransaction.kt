package com.rvc.app

/**
 * Enforces the destructive-operation boundary for role deletion: a currently selected role must
 * finish the shared lifecycle stop transaction before its files can be removed.
 */
internal object RoleDeletionTransaction {
    suspend fun <T> run(
        isCurrentRole: Boolean,
        stopAndAwait: suspend () -> Unit,
        delete: suspend () -> T,
    ): T {
        if (isCurrentRole) stopAndAwait()
        return delete()
    }
}
