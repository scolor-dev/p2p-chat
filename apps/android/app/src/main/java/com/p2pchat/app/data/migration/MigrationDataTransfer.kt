package com.p2pchat.app.data.migration

import com.p2pchat.app.data.peer.PeerSession
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

class MigrationDataTransfer(
    private val dataStore: MigrationDataStore,
    private val transferManager: MigrationTransferManager
) {

    /**
     * 旧端末：データベースからデータを取得して送信する
     */
    suspend fun send(
        session: PeerSession,
        sessionId: String
    ) {
        val migrationData = dataStore.exportData()

        val json = Json.encodeToString(migrationData)

        val bytes = json.toByteArray(Charsets.UTF_8)

        transferManager.sendData(
            session = session,
            sessionId = sessionId,
            data = bytes
        )
    }

    /**
     * 新端末：データを受信してデータベースに保存する
     */
    suspend fun receive(
        session: PeerSession,
        sessionId: String
    ) {
        transferManager.receiveData(
            session = session,
            sessionId = sessionId
        ) { bytes ->

            val json = bytes.toString(Charsets.UTF_8)

            val migrationData =
                Json.decodeFromString<MigrationData>(json)

            dataStore.importData(migrationData)
        }
    }

    /**
     * 新端末：正式移行用のデータ受信。
     *
     * SHA-256検証済みデータを暗号化して一時保存する。
     *
     * この段階ではRoomデータを変更しない。
     * 正式identityの変更や旧端末の失効も行わない。
     *
     * 一時保存に成功した場合のみ、
     * MigrationTransferManagerが最終ACKを送信する。
     */
    suspend fun receiveToStaging(
        session: PeerSession,
        sessionId: String,
        staging: MigrationDataStaging
    ) {
        require(sessionId.isNotBlank()) {
            "移行セッションIDがありません"
        }

        transferManager.receiveData(
            session = session,
            sessionId = sessionId
        ) { bytes ->

            val json = bytes.toString(Charsets.UTF_8)

            val migrationData =
                Json.decodeFromString<MigrationData>(json)

            staging.stage(
                sessionId = sessionId,
                data = migrationData
            )
        }
    }
}