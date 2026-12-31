package com.p2pchat.app.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface ReadStateDao {
    @Query("SELECT * FROM read_states")
    fun observeAll(): Flow<List<ReadStateEntity>>

    @Query("SELECT readUpTo FROM read_states WHERE deviceId = :deviceId")
    suspend fun getReadUpTo(deviceId: String): Long?

    @Upsert
    suspend fun upsert(state: ReadStateEntity)

    /** 機種変更用に既読状態を一括取得する */
    @Query("SELECT * FROM read_states")
    suspend fun getAll(): List<ReadStateEntity>

    /** データ置き換え時に既読状態を削除する */
    @Query("DELETE FROM read_states")
    suspend fun deleteAll()
}