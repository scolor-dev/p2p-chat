package com.p2pchat.app.data.migration

import androidx.room.withTransaction
import com.p2pchat.app.data.db.AppDatabase
import com.p2pchat.app.data.db.ContactEntity
import com.p2pchat.app.data.db.MessageEntity
import com.p2pchat.app.data.db.ReadStateEntity
import kotlinx.serialization.Serializable

@Serializable
data class MigrationContact(
    val deviceId: String,
    val name: String,
    val publicKey: String,
    val createdAt: Long
)

@Serializable
data class MigrationMessage(
    val id: String,
    val deviceId: String,
    val direction: String,
    val body: String,
    val status: String,
    val sentAt: Long
)

@Serializable
data class MigrationReadState(
    val deviceId: String,
    val readUpTo: Long
)

@Serializable
data class MigrationData(
    val contacts: List<MigrationContact>,
    val messages: List<MigrationMessage>,
    val readStates: List<MigrationReadState> = emptyList()
)

class MigrationDataStore(
    private val database: AppDatabase
) {

    /**
     * 旧端末から移行対象データを取得する。
     */
    suspend fun exportData(): MigrationData {
        val contacts = database.contactDao().getAll()
        val messages = database.messageDao().getAllMessages()
        val readStates = database.readStateDao().getAll()

        return MigrationData(
            contacts = contacts.map {
                MigrationContact(
                    deviceId = it.deviceId,
                    name = it.name,
                    publicKey = it.publicKey,
                    createdAt = it.createdAt
                )
            },
            messages = messages.map {
                MigrationMessage(
                    id = it.id,
                    deviceId = it.deviceId,
                    direction = it.direction,
                    body = it.body,
                    status = it.status,
                    sentAt = it.sentAt
                )
            },
            readStates = readStates.map {
                MigrationReadState(
                    deviceId = it.deviceId,
                    readUpTo = it.readUpTo
                )
            }
        )
    }

    /**
     * 新端末へ受信したデータを保存する。
     */
    suspend fun importData(data: MigrationData) {
        database.withTransaction {

            for (contact in data.contacts) {
                val existing = database.contactDao()
                    .getByDeviceId(contact.deviceId)

                if (existing == null) {
                    database.contactDao().upsert(
                        ContactEntity(
                            deviceId = contact.deviceId,
                            name = contact.name,
                            publicKey = contact.publicKey,
                            isVerified = false,
                            createdAt = contact.createdAt
                        )
                    )
                }
            }

            for (message in data.messages) {
                val existing = database.messageDao()
                    .getById(message.id)

                if (existing == null) {
                    database.messageDao().upsert(
                        MessageEntity(
                            id = message.id,
                            deviceId = message.deviceId,
                            direction = message.direction,
                            body = message.body,
                            status = if (message.status == "SENDING") {
                                "FAILED"
                            } else {
                                message.status
                            },
                            sentAt = message.sentAt
                        )
                    )
                }
            }

            for (readState in data.readStates) {
                val existing = database.readStateDao()
                    .getReadUpTo(readState.deviceId)

                if (existing == null) {
                    database.readStateDao().upsert(
                        ReadStateEntity(
                            deviceId = readState.deviceId,
                            readUpTo = readState.readUpTo
                        )
                    )
                }
            }
        }
    }

    /**
     * 新端末の既存データを移行データに置き換える。
     *
     * Roomトランザクション内で実行するため、
     * 保存途中で例外が発生した場合はロールバックする。
     *
     * 注意：
     * このメソッドは既存のRoomデータを削除する。
     * 正式移行フローへの接続は安全性確認後に行う。
     */
    suspend fun replaceData(data: MigrationData) {
        database.withTransaction {

            database.messageDao().deleteAll()
            database.readStateDao().deleteAll()
            database.contactDao().deleteAll()

            for (contact in data.contacts) {
                database.contactDao().upsert(
                    ContactEntity(
                        deviceId = contact.deviceId,
                        name = contact.name,
                        publicKey = contact.publicKey,
                        isVerified = false,
                        createdAt = contact.createdAt
                    )
                )
            }

            for (message in data.messages) {
                database.messageDao().upsert(
                    MessageEntity(
                        id = message.id,
                        deviceId = message.deviceId,
                        direction = message.direction,
                        body = message.body,
                        status = if (message.status == "SENDING") {
                            "FAILED"
                        } else {
                            message.status
                        },
                        sentAt = message.sentAt
                    )
                )
            }

            for (readState in data.readStates) {
                database.readStateDao().upsert(
                    ReadStateEntity(
                        deviceId = readState.deviceId,
                        readUpTo = readState.readUpTo
                    )
                )
            }
        }
    }

    /**
     * 旧端末のRoomデータを一括削除する。
     *
     * 連絡先・メッセージ・既読状態を
     * 1つのRoomトランザクションで削除する。
     *
     * 途中で例外が発生した場合、
     * Roomの変更はロールバックされる。
     *
     * 【重要】
     * このメソッド自身は移行完了を確認しない。
     *
     * 呼び出し側で以下を確認する必要がある。
     *
     * 1. サーバーの正式移行完了
     * 2. 保存済みsessionIdとoldDeviceIdの一致
     * 3. 削除対象が旧端末のデータであること
     * 4. 削除進行状態の永続化
     *
     * 現段階では正式フローから呼び出さない。
     *
     * identity・秘密鍵・CleanupTokenは削除しない。
     */
    suspend fun clearOldDeviceRoomData() {
        database.withTransaction {

            // メッセージを削除
            database.messageDao().deleteAll()

            // 既読状態を削除
            database.readStateDao().deleteAll()

            // 連絡先を削除
            database.contactDao().deleteAll()
        }
    }
}