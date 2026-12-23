package com.p2pchat.app.data.presence

import kotlinx.coroutines.flow.MutableStateFlow

class FakePresenceRepository(
    initialStatuses: Map<String, Boolean> = emptyMap(),
) : PresenceRepository {
    override val onlineStatuses = MutableStateFlow(initialStatuses)
    var refreshCalls = 0
        private set

    override fun start() = Unit

    override suspend fun refresh() {
        refreshCalls++
    }
}
