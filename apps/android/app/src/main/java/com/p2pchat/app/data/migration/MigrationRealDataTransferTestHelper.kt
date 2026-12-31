package com.p2pchat.app.data.migration

import android.content.Context
import androidx.room.Room
import com.p2pchat.app.data.db.AppDatabase
import com.p2pchat.app.data.peer.PeerSession

/**
 * 開発用：テスト専用Roomを使用した機種変更データ転送。
 *
 * 通常のアプリDBにはアクセスしない。
 * 端末登録・旧端末失効も行わない。
 */
class MigrationRealDataTransferTestHelper(
    private val context: Context
) {

    private fun createTestDatabase(): AppDatabase {
        return Room.inMemoryDatabaseBuilder(
            context.applicationContext,
            AppDatabase::class.java
        ).build()
    }

    private fun createVerifiedTransfer(
        database: AppDatabase
    ): MigrationVerifiedTransfer {

        val dataStore = MigrationDataStore(database)

        val dataTransfer = MigrationDataTransfer(
            dataStore = dataStore,
            transferManager = MigrationTransferManager()
        )

        return MigrationVerifiedTransfer(
            authenticator = MigrationPeerAuthenticator(),
            dataTransfer = dataTransfer
        )
    }

    /**
     * 旧端末：テスト専用データを送信する。
     */
    suspend fun send(
        session: PeerSession,
        sessionId: String,
        secret: String
    ) {
        val database = createTestDatabase()

        try {
            val dataStore = MigrationDataStore(database)

            val testData = MigrationData(
                contacts = listOf(
                    MigrationContact(
                        deviceId = "migration-test-contact-001",
                        name = "Migration Test",
                        publicKey = "test-public-key",
                        createdAt = 1000L
                    )
                ),
                messages = listOf(
                    MigrationMessage(
                        id = "migration-test-message-001",
                        deviceId = "migration-test-contact-001",
                        direction = "OUTGOING",
                        body = "機種変更テスト1",
                        status = "SENT",
                        sentAt = 1000L
                    ),
                    MigrationMessage(
                        id = "migration-test-message-002",
                        deviceId = "migration-test-contact-001",
                        direction = "OUTGOING",
                        body = "機種変更テスト2",
                        status = "SENT",
                        sentAt = 2000L
                    )
                )
            )

            // テスト専用Roomにデータを準備
            dataStore.importData(testData)

            // 相互認証後にRoomから読み出して送信
            createVerifiedTransfer(database).send(
                session = session,
                sessionId = sessionId,
                secret = secret
            )

        } finally {
            database.close()
        }
    }

    /**
     * 新端末：テスト専用Roomにデータを保存する。
     *
     * 保存後に内容を検証する。
     */
    suspend fun receive(
        session: PeerSession,
        sessionId: String,
        secret: String
    ): MigrationData {

        val database = createTestDatabase()

        try {
            val dataStore = MigrationDataStore(database)

            // 相互認証・受信・整合性検証・Room保存
            createVerifiedTransfer(database).receive(
                session = session,
                sessionId = sessionId,
                secret = secret
            )

            // 保存されたデータを再取得
            val receivedData = dataStore.exportData()

            check(receivedData.contacts.size == 1) {
                "テスト連絡先の保存件数が一致しません"
            }

            check(receivedData.messages.size == 2) {
                "テストメッセージの保存件数が一致しません"
            }

            check(
                receivedData.contacts.single().deviceId ==
                        "migration-test-contact-001"
            ) {
                "テスト連絡先が一致しません"
            }

            check(
                receivedData.messages.map { it.id }.toSet() ==
                        setOf(
                            "migration-test-message-001",
                            "migration-test-message-002"
                        )
            ) {
                "テストメッセージが一致しません"
            }

            check(
                receivedData.messages.map { it.body }.toSet() ==
                        setOf(
                            "機種変更テスト1",
                            "機種変更テスト2"
                        )
            ) {
                "テストメッセージの内容が一致しません"
            }

            return receivedData

        } finally {
            database.close()
        }
    }
}
