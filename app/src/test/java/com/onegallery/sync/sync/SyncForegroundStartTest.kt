package com.onegallery.sync.sync

import com.onegallery.sync.TestApplication
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestApplication::class)
class SyncForegroundStartTest {

    @Test
    fun runningStart_staysUp() {
        assertFalse(
            shouldShutdownForegroundService(
                commandGeneration = 1,
                latestGeneration = 1,
                stopAtGeneration = 0,
                actionStop = false,
            ),
        )
    }

    @Test
    fun stopBeforeForeground_shutsDownOnlyAfterPromote() {
        assertTrue(
            shouldShutdownForegroundService(
                commandGeneration = 4,
                latestGeneration = 4,
                stopAtGeneration = 4,
                actionStop = false,
            ),
        )
    }

    @Test
    fun newerStart_ignoresPreviousStop() {
        assertFalse(
            shouldShutdownForegroundService(
                commandGeneration = 6,
                latestGeneration = 6,
                stopAtGeneration = 5,
                actionStop = false,
            ),
        )
        assertFalse(
            shouldShutdownForegroundService(
                commandGeneration = 5,
                latestGeneration = 6,
                stopAtGeneration = 5,
                actionStop = true,
            ),
        )
    }

    @Test
    fun keepAlive_skipsWhileTheGalleryIsOpenOrAlreadyHeld() {
        assertFalse(
            shouldStartForegroundKeepAlive(
                appInForeground = true,
                alreadyTracked = false,
            ),
        )
        assertFalse(
            shouldStartForegroundKeepAlive(
                appInForeground = false,
                alreadyTracked = true,
            ),
        )
        assertTrue(
            shouldStartForegroundKeepAlive(
                appInForeground = false,
                alreadyTracked = false,
            ),
        )
    }

    @Test
    fun finishedSyncDoesNotStayActiveJustBecauseThumbnailsHoldTheMutex() {
        assertFalse(
            coreSyncHoldsProcess(
                isRunning = false,
                uiHandoffActive = false,
                serviceRunActive = false,
            ),
        )
        assertTrue(
            coreSyncHoldsProcess(
                isRunning = true,
                uiHandoffActive = false,
                serviceRunActive = false,
            ),
        )
    }

    @Test
    fun readyTextStaysOutOfTheNotification() {
        assertTrue(notificationTextIsIdleReady("Pronto para sincronizar."))
        assertTrue(notificationTextIsIdleReady("pronto pra sincronizar"))
        assertFalse(notificationTextIsIdleReady("Listando pasta no OneDrive… 12%"))
    }

    @Test
    fun idleNotificationDoesNotSpin() {
        assertFalse(
            syncNotificationProgressIndeterminate(
                percent = null,
                isRunning = false,
                groupedSyncProcess = false,
                prefetchingThumbnails = false,
                thumbnailWorkActive = false,
                indexingCaptureDate = false,
                syncStartPending = false,
                phaseIdle = true,
            ),
        )
        assertTrue(
            syncNotificationProgressIndeterminate(
                percent = null,
                isRunning = true,
                groupedSyncProcess = false,
                prefetchingThumbnails = false,
                thumbnailWorkActive = false,
                indexingCaptureDate = false,
                syncStartPending = false,
                phaseIdle = false,
            ),
        )
        assertFalse(
            syncNotificationProgressIndeterminate(
                percent = 40,
                isRunning = true,
                groupedSyncProcess = false,
                prefetchingThumbnails = false,
                thumbnailWorkActive = false,
                indexingCaptureDate = false,
                syncStartPending = false,
                phaseIdle = false,
            ),
        )
    }

    @Test
    fun notification_onlyWhileSyncOrItsWorker() {
        assertTrue(shouldHoldSyncNotification(syncRunning = true, syncWorkerSession = false))
        assertTrue(shouldHoldSyncNotification(syncRunning = false, syncWorkerSession = true))
        assertTrue(
            shouldHoldSyncNotification(
                syncRunning = false,
                syncWorkerSession = false,
                prefetchingThumbnails = true,
            ),
        )
        assertTrue(
            shouldHoldSyncNotification(
                syncRunning = false,
                syncWorkerSession = false,
                indexingCaptureDate = true,
            ),
        )
        assertTrue(
            shouldHoldSyncNotification(
                syncRunning = false,
                syncWorkerSession = false,
                groupedSyncProcess = true,
            ),
        )
        assertFalse(shouldHoldSyncNotification(syncRunning = false, syncWorkerSession = false))
    }

    @Test
    fun pendingStop_doesNotReuseTheRunningService() {
        assertTrue(
            shouldReuseRunningForegroundService(
                foregroundReady = true,
                latestGeneration = 4,
                stopAtGeneration = 3,
            ),
        )
        assertFalse(
            shouldReuseRunningForegroundService(
                foregroundReady = true,
                latestGeneration = 4,
                stopAtGeneration = 4,
            ),
        )
        assertFalse(
            shouldReuseRunningForegroundService(
                foregroundReady = false,
                latestGeneration = 4,
                stopAtGeneration = 0,
            ),
        )
    }

    @Test
    fun backgroundReturn_doesNotTreatKeepAliveAsANewSync() {
        assertTrue(
            shouldReuseRunningForegroundService(
                foregroundReady = true,
                latestGeneration = 2,
                stopAtGeneration = 0,
            ),
        )
    }

    @Test
    fun visibleNotification_waitsFiveSeconds() {
        org.junit.Assert.assertEquals(5_000L, SyncForegroundNotifications.VISIBLE_DELAY_MS)
        assertFalse(SyncForegroundNotifications.visibleNotificationAllowed)
    }

    @Test
    fun foregroundGate_opensWhenTheServicePromotes() {
        val gate = ForegroundReadyGate()
        gate.close()
        gate.open()
        gate.await(50)
    }

    @Test
    fun currentStop_shutsDown() {
        assertTrue(
            shouldShutdownForegroundService(
                commandGeneration = 3,
                latestGeneration = 3,
                stopAtGeneration = 3,
                actionStop = true,
            ),
        )
    }
}
