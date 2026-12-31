package com.p2pchat.app.data.migration

import kotlinx.serialization.Serializable

@Serializable
data class MigrationTransferMessage(
    val type: String,
    val sessionId: String,
    val sequence: Int = 0,
    val totalChunks: Int = 0,
    val data: String? = null,
    val checksum: String? = null
)