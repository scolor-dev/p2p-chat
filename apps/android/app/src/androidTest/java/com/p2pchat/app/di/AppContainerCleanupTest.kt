package com.p2pchat.app.di

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2pchat.app.data.migration.MigrationCleanupCoordinator
import com.p2pchat.app.data.migration.MigrationCleanupProgressStore
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

/**
 * AppContainerのCleanup依存関係テスト。
 *
 * Cleanup関連の部品が正しく生成され、
 * 同一インスタンスが再利用されることを確認する。
 *
 * さらに、本番Cleanupに必要な削除コールバックが
 * Coordinatorへ接続されていることを確認する。
 *
 * このテストでは以下を実行しない。
 *
 * - Cleanupの安全判定
 * - サーバーへの通信
 * - Cleanup進行状態の保存
 * - Roomデータ削除
 * - identity削除
 * - Keystore秘密鍵削除
 *
 * 本番のチャットデータは変更しない。
 */
@RunWith(AndroidJUnit4::class)
class AppContainerCleanupTest {

    private fun createContainer(): AppContainer {
        val context =
            InstrumentationRegistry
                .getInstrumentation()
                .targetContext
                .applicationContext

        return AppContainer(context)
    }

    /**
     * Coordinatorのprivateフィールドを取得する。
     *
     * コールバックの存在確認だけを行い、
     * コールバック自体は実行しない。
     */
    private fun getCoordinatorField(
        coordinator: MigrationCleanupCoordinator,
        fieldName: String
    ): Any? {

        val field =
            MigrationCleanupCoordinator::class.java
                .getDeclaredField(fieldName)

        field.isAccessible = true

        return field.get(coordinator)
    }

    /**
     * Cleanup進行状態の保存クラスを取得できる。
     */
    @Test
    fun cleanupProgressStoreCanBeResolved() {

        val container = createContainer()

        val store: MigrationCleanupProgressStore =
            container.migrationCleanupProgressStore

        assertNotNull(store)
    }

    /**
     * Cleanup安全判定Coordinatorを取得できる。
     *
     * 取得するだけでinspectReadinessなどは実行しない。
     */
    @Test
    fun cleanupCoordinatorCanBeResolved() {

        val container = createContainer()

        val coordinator: MigrationCleanupCoordinator =
            container.migrationCleanupCoordinator

        assertNotNull(coordinator)
    }

    /**
     * Cleanup進行状態の保存クラスは
     * 同じAppContainer内で再利用される。
     */
    @Test
    fun cleanupProgressStoreIsSingletonWithinContainer() {

        val container = createContainer()

        val first =
            container.migrationCleanupProgressStore

        val second =
            container.migrationCleanupProgressStore

        assertSame(first, second)
    }

    /**
     * CleanupCoordinatorは
     * 同じAppContainer内で再利用される。
     */
    @Test
    fun cleanupCoordinatorIsSingletonWithinContainer() {

        val container = createContainer()

        val first =
            container.migrationCleanupCoordinator

        val second =
            container.migrationCleanupCoordinator

        assertSame(first, second)
    }

    // -------------------------------------------------
    // 本番Cleanupコールバック接続テスト
    // -------------------------------------------------

    /**
     * Room削除コールバックが接続されている。
     *
     * Roomデータの削除は実行しない。
     */
    @Test
    fun roomCleanupCallbackIsConnected() {

        val container = createContainer()

        val coordinator =
            container.migrationCleanupCoordinator

        val callback = getCoordinatorField(
            coordinator = coordinator,
            fieldName = "clearRoomData"
        )

        assertNotNull(
            "Room削除コールバックが未接続です",
            callback
        )
    }

    /**
     * Keystore秘密鍵削除コールバックが接続されている。
     *
     * 秘密鍵の削除は実行しない。
     */
    @Test
    fun keyCleanupCallbackIsConnected() {

        val container = createContainer()

        val coordinator =
            container.migrationCleanupCoordinator

        val callback = getCoordinatorField(
            coordinator = coordinator,
            fieldName = "deleteDeviceKey"
        )

        assertNotNull(
            "Keystore削除コールバックが未接続です",
            callback
        )
    }

    /**
     * 正式identity削除コールバックが接続されている。
     *
     * identityの削除は実行しない。
     */
    @Test
    fun identityCleanupCallbackIsConnected() {

        val container = createContainer()

        val coordinator =
            container.migrationCleanupCoordinator

        val callback = getCoordinatorField(
            coordinator = coordinator,
            fieldName = "clearOfficialIdentity"
        )

        assertNotNull(
            "identity削除コールバックが未接続です",
            callback
        )
    }

    /**
     * Keystore秘密鍵存在確認コールバックが接続されている。
     *
     * 存在確認コールバック自体は実行しない。
     */
    @Test
    fun deviceKeyExistsCallbackIsConnected() {

        val container = createContainer()

        val coordinator =
            container.migrationCleanupCoordinator

        val callback = getCoordinatorField(
            coordinator = coordinator,
            fieldName = "deviceKeyExists"
        )

        assertNotNull(
            "秘密鍵存在確認コールバックが未接続です",
            callback
        )
    }
}