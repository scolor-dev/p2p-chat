package com.p2pchat.app.ui.migration

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class LocalCommitRecoveryControlsTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun recoveryButtonAppearsWhenResumable() {
        composeRule.setContent {
            LocalCommitRecoveryControls(
                canResume = true,
                isBusy = false,
                onClick = {}
            )
        }

        composeRule.onNodeWithText("保存済みの機種変更を再開").assertIsDisplayed()
    }

    @Test
    fun recoveryButtonIsAbsentWhenNotResumable() {
        composeRule.setContent {
            LocalCommitRecoveryControls(
                canResume = false,
                isBusy = false,
                onClick = {}
            )
        }

        composeRule.onNodeWithText("保存済みの機種変更を再開").assertDoesNotExist()
    }

    @Test
    fun recoveryButtonIsDisabledWhenBusy() {
        composeRule.setContent {
            LocalCommitRecoveryControls(
                canResume = true,
                isBusy = true,
                onClick = {}
            )
        }

        composeRule.onNodeWithText("保存済みの機種変更を再開").assertIsNotEnabled()
    }

    @Test
    fun recoveryButtonCallsOnlyItsUiCallback() {
        var clickCount = 0
        composeRule.setContent {
            LocalCommitRecoveryControls(
                canResume = true,
                isBusy = false,
                onClick = { clickCount++ }
            )
        }

        composeRule.onNodeWithText("保存済みの機種変更を再開").performClick()
        composeRule.runOnIdle { assertEquals(1, clickCount) }
    }

    @Test
    fun dialogCancelDoesNotConfirm() {
        var confirmCount = 0
        var dismissCount = 0
        composeRule.setContent {
            LocalCommitConfirmationDialog(
                onDismiss = { dismissCount++ },
                onConfirm = { confirmCount++ }
            )
        }

        composeRule.onNodeWithText("新端末のデータを確定").assertIsDisplayed()
        composeRule.onNodeWithText("キャンセル").performClick()
        composeRule.runOnIdle {
            assertEquals(0, confirmCount)
            assertEquals(1, dismissCount)
        }
    }

    @Test
    fun dialogConfirmCallsOnlyInjectedCallback() {
        var confirmCount = 0
        composeRule.setContent {
            LocalCommitConfirmationDialog(
                onDismiss = {},
                onConfirm = { confirmCount++ }
            )
        }

        composeRule.onNodeWithText("確定する").performClick()
        composeRule.runOnIdle { assertEquals(1, confirmCount) }
    }
}
