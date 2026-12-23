package com.p2pchat.app.data.presence

import com.p2pchat.app.data.contact.Contact
import com.p2pchat.app.data.contact.ContactRepository
import com.p2pchat.app.data.settings.FakeAppPreferencesRepository
import com.p2pchat.app.data.signaling.FakeSignalingClient
import com.p2pchat.app.data.signaling.IncomingSignal
import com.p2pchat.app.data.signaling.OutgoingSignal
import com.p2pchat.app.data.signaling.SignalingState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultPresenceRepositoryTest {

    private class FakeContactRepository : ContactRepository {
        val contacts = MutableStateFlow<List<Contact>>(emptyList())
        override fun observeContacts(): Flow<List<Contact>> = contacts
        override suspend fun getContact(deviceId: String): Contact? = contacts.value.find { it.deviceId == deviceId }
        override suspend fun saveContact(contact: Contact) { contacts.value = contacts.value + contact }
        override suspend fun updateName(deviceId: String, name: String) = Unit
        override suspend fun updateVerified(deviceId: String, isVerified: Boolean) = Unit
        override suspend fun deleteContact(deviceId: String) = Unit
    }

    private val signaling = FakeSignalingClient()
    private val preferences = FakeAppPreferencesRepository(onlineStatusVisible = true)
    private val contacts = FakeContactRepository()

    private fun TestScope.startedRepo(): DefaultPresenceRepository = DefaultPresenceRepository(
        signaling = signaling,
        preferences = preferences,
        contactRepository = contacts,
        scope = TestScope(UnconfinedTestDispatcher(testScheduler)),
    ).also { it.start() }

    @Test
    fun Ready時に現在の表示設定と連絡先照会を送り応答を反映する() = runTest {
        contacts.contacts.value = listOf(
            Contact("a1", "Alice", "", true, 1L),
            Contact("b2", "Bob", "", false, 2L),
        )
        val repo = startedRepo()
        assertTrue(signaling.sent.isEmpty())

        signaling.state.value = SignalingState.Ready("self")

        assertTrue(OutgoingSignal.Presence(visible = true) in signaling.sent)
        assertTrue(OutgoingSignal.PresenceQuery(listOf("a1", "b2")) in signaling.sent)

        signaling.incoming.emit(IncomingSignal.Presence(mapOf("a1" to true, "b2" to false)))

        assertEquals(mapOf("a1" to true, "b2" to false), repo.onlineStatuses.value)
    }

    @Test
    fun 非表示設定のままReadyになるとfalseを送り設定変更時も即座に送信する() = runTest {
        preferences.onlineStatusVisible.value = false
        val repo = startedRepo()

        signaling.state.value = SignalingState.Ready("self")

        assertEquals(listOf<OutgoingSignal>(OutgoingSignal.Presence(visible = false)), signaling.sent)

        signaling.sent.clear()
        preferences.setOnlineStatusVisible(true)

        assertEquals(listOf<OutgoingSignal>(OutgoingSignal.Presence(visible = true)), signaling.sent)

        // 切断されるとオンライン状態のキャッシュはクリアされる
        signaling.incoming.emit(IncomingSignal.Presence(mapOf("a1" to true)))
        assertEquals(mapOf("a1" to true), repo.onlineStatuses.value)

        signaling.state.value = SignalingState.Stopped
        assertTrue(repo.onlineStatuses.value.isEmpty())
    }

    @Test
    fun refreshで現在の連絡先を200件ずつ分割して照会する() = runTest {
        val repo = startedRepo()
        contacts.contacts.value = (1..205).map { i ->
            Contact("dev-$i", "User $i", "", false, i.toLong())
        }
        signaling.state.value = SignalingState.Ready("self")
        signaling.sent.clear()

        repo.refresh()

        val queries = signaling.sent.filterIsInstance<OutgoingSignal.PresenceQuery>()
        assertEquals(2, queries.size)
        assertEquals(200, queries[0].ids.size)
        assertEquals(5, queries[1].ids.size)
    }

    @Test
    fun 再照会を開始すると前回の状態を消し応答で更新する() = runTest {
        val repo = startedRepo()
        contacts.contacts.value = listOf(Contact("a1", "Alice", "", false, 1L))
        signaling.state.value = SignalingState.Ready("self")
        signaling.incoming.emit(IncomingSignal.Presence(mapOf("a1" to true)))
        assertEquals(mapOf("a1" to true), repo.onlineStatuses.value)

        repo.refresh()

        assertTrue(repo.onlineStatuses.value.isEmpty())
        signaling.incoming.emit(IncomingSignal.Presence(mapOf("a1" to false)))
        assertEquals(mapOf("a1" to false), repo.onlineStatuses.value)
    }

    @Test
    fun Readyでないときはrefreshしても送信しない() = runTest {
        val repo = startedRepo()
        contacts.contacts.value = listOf(Contact("a1", "Alice", "", false, 1L))

        repo.refresh()

        assertTrue(signaling.sent.isEmpty())
    }

    @Test
    fun オフライン中にPresence信号が流れてもキャッシュは更新されない() = runTest {
        val repo = startedRepo()
        signaling.state.value = SignalingState.Stopped

        signaling.incoming.emit(IncomingSignal.Presence(mapOf("a1" to true)))

        assertTrue(repo.onlineStatuses.value.isEmpty())
    }

    @Test
    fun 空白や重複するdeviceIdを含む連絡先一覧も正常に重複排除される() = runTest {
        startedRepo()
        contacts.contacts.value = listOf(
            Contact("a1", "Alice", "", false, 1L),
            Contact("", "Blank", "", false, 2L),
            Contact("a1", "Alice Duplicate", "", false, 3L),
            Contact("b2", "Bob", "", false, 4L),
        )
        signaling.state.value = SignalingState.Ready("self")

        val queries = signaling.sent.filterIsInstance<OutgoingSignal.PresenceQuery>()
        assertEquals(1, queries.size)
        assertEquals(listOf("a1", "b2"), queries.single().ids)
    }

    @Test
    fun 連絡先が削除された場合onlineStatusesからも即座に除外される() = runTest {
        val repo = startedRepo()
        contacts.contacts.value = listOf(
            Contact("a1", "Alice", "", false, 1L),
            Contact("b2", "Bob", "", false, 2L),
        )
        signaling.state.value = SignalingState.Ready("self")
        signaling.incoming.emit(IncomingSignal.Presence(mapOf("a1" to true, "b2" to true)))
        assertEquals(mapOf("a1" to true, "b2" to true), repo.onlineStatuses.value)

        // a1 を削除
        contacts.contacts.value = listOf(Contact("b2", "Bob", "", false, 2L))

        assertTrue(repo.onlineStatuses.value.isEmpty())
        signaling.incoming.emit(IncomingSignal.Presence(mapOf("b2" to true)))
        assertEquals(mapOf("b2" to true), repo.onlineStatuses.value)
    }
}
