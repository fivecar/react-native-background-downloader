package com.eko

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.eko.uidt.UIDTConstants
import com.eko.uidt.UIDTJobRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowJobScheduler
import java.io.File

/**
 * A resumed download appends to the partial file, so it has to continue from the
 * file's length. Continuing from a saved count that doesn't match it either keeps
 * only the tail (no file) or duplicates bytes (the count lags the file).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowVisibility::class])
class DownloaderResumeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val jobScheduler: JobScheduler
        get() = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

    private val listener = object : ResumableDownloader.DownloadListener {
        override fun onBegin(id: String, expectedBytes: Long, headers: Map<String, String>) = Unit
        override fun onProgress(id: String, bytesDownloaded: Long, bytesTotal: Long) = Unit
        override fun onComplete(id: String, location: String, bytesDownloaded: Long, bytesTotal: Long) = Unit
        override fun onError(id: String, error: String, errorCode: Int) = Unit
    }

    @Before
    fun clearScheduler() {
        jobScheduler.cancelAll()
        UIDTJobRegistry.activeJobs.clear()
        ShadowVisibility.isVisible = true
        ShadowVisibility.pendingReason = JobScheduler.PENDING_JOB_REASON_CONSTRAINT_CONNECTIVITY
    }

    private fun pauseAndResume(destination: File, bytesDownloaded: Long, context: Context = this.context): Long {
        resume(destination, bytesDownloaded, context)
        return jobScheduler.allPendingJobs.single().extras.getLong(UIDTConstants.KEY_START_BYTE)
    }

    private fun resume(destination: File, bytesDownloaded: Long, context: Context) {
        val downloader = Downloader(context)
        downloader.savePausedDownloadState(
            Downloader.PausedDownloadInfo(
                configId = "paused",
                url = "https://example.com/file",
                destination = destination.absolutePath,
                headers = mapOf("Authorization" to "token"),
                bytesDownloaded = bytesDownloaded,
                bytesTotal = 1000,
                metadata = "{}",
                isAllowedOverMetered = true
            )
        )
        assertTrue(downloader.resume("paused", listener))
    }

    @Test
    fun `a paused DownloadManager download whose file is gone starts over`() {
        // Pausing a DownloadManager download removes it, and its partial file with it
        assertEquals(0L, pauseAndResume(File(tempFolder.root, "removed.bin"), bytesDownloaded = 400))
    }

    @Test
    fun `a resume continues from the partial file, not a lagging saved count`() {
        val partial = tempFolder.newFile("partial.bin").apply { writeBytes(ByteArray(600)) }

        assertEquals(600L, pauseAndResume(partial, bytesDownloaded = 400))
    }

    /** The app is in the background, where Android refuses foreground services too. */
    private inner class BackgroundContext(
        private val allowsService: Boolean = false,
        private val hasServicePermission: Boolean = true
    ) : ContextWrapper(context) {
        var serviceStarts = 0

        override fun startForegroundService(service: Intent): ComponentName? {
            serviceStarts++
            return if (allowsService) null else throw IllegalStateException("startForegroundService() not allowed")
        }

        override fun checkSelfPermission(permission: String): Int =
            if (permission != Manifest.permission.FOREGROUND_SERVICE_DATA_SYNC || hasServicePermission) {
                PackageManager.PERMISSION_GRANTED
            } else {
                PackageManager.PERMISSION_DENIED
            }
    }

    @Test
    fun `a download resumed in the background becomes an ordinary job`() {
        val partial = tempFolder.newFile("background.bin").apply { writeBytes(ByteArray(600)) }
        ShadowVisibility.isVisible = false

        assertEquals(600L, pauseAndResume(partial, bytesDownloaded = 600, context = BackgroundContext()))

        val job = jobScheduler.allPendingJobs.single()
        assertFalse(job.isUserInitiated)
        assertEquals("only the rest of the file", 400L, job.estimatedNetworkDownloadBytes)
        assertEquals(400L, job.minimumNetworkChunkBytes)
    }

    @Test
    fun `an ordinary job becomes a user-initiated one once the app is visible`() {
        val partial = tempFolder.newFile("promoted.bin").apply { writeBytes(ByteArray(600)) }
        ShadowVisibility.isVisible = false
        pauseAndResume(partial, bytesDownloaded = 600, context = BackgroundContext())

        UIDTDownloadJobService.promoteWaitingJobs(context)
        assertFalse("still in the background", jobScheduler.allPendingJobs.single().isUserInitiated)
        assertEquals("token", UIDTJobRegistry.loadResumeState(context, "paused")?.first?.get("Authorization"))

        ShadowVisibility.isVisible = true
        UIDTDownloadJobService.promoteWaitingJobs(context)
        val job = jobScheduler.allPendingJobs.single()
        assertTrue(job.isUserInitiated)
        assertEquals(600L, job.extras.getLong(UIDTConstants.KEY_START_BYTE))
        assertEquals("token", UIDTJobRegistry.loadResumeState(context, "paused")?.first?.get("Authorization"))
    }

    @Test
    fun `without its permission, the service isn't started and an ordinary job takes the download`() {
        val partial = tempFolder.newFile("no-permission.bin").apply { writeBytes(ByteArray(600)) }
        val background = BackgroundContext(allowsService = true, hasServicePermission = false)
        ShadowVisibility.isVisible = false

        assertEquals(600L, pauseAndResume(partial, bytesDownloaded = 600, context = background))

        assertEquals(0, background.serviceStarts)
        assertFalse(jobScheduler.allPendingJobs.single().isUserInitiated)
    }

    @Test
    fun `a job that has just finished isn't started again`() {
        val partial = tempFolder.newFile("finished.bin").apply { writeBytes(ByteArray(600)) }
        ShadowVisibility.isVisible = false
        pauseAndResume(partial, bytesDownloaded = 600, context = BackgroundContext())
        ShadowVisibility.isVisible = true

        // It has left our registry, but the system still lists it
        ShadowVisibility.pendingReason = JobScheduler.PENDING_JOB_REASON_EXECUTING
        UIDTDownloadJobService.promoteWaitingJobs(context)

        assertFalse(jobScheduler.allPendingJobs.single().isUserInitiated)
    }

    @Test
    fun `an ordinary job that starts over in every run is given up`() {
        val timeout = JobParameters.STOP_REASON_TIMEOUT
        assertFalse("the first run", UIDTDownloadJobService.isGoingInCircles(timeout, 500, furthestByte = 0))
        assertFalse("a run that continued", UIDTDownloadJobService.isGoingInCircles(timeout, 900, furthestByte = 500))
        assertFalse("a run without data", UIDTDownloadJobService.isGoingInCircles(timeout, 500, furthestByte = 500))
        assertTrue("a run that started over", UIDTDownloadJobService.isGoingInCircles(timeout, 499, furthestByte = 500))
        val noNetwork = JobParameters.STOP_REASON_CONSTRAINT_CONNECTIVITY
        assertFalse(UIDTDownloadJobService.isGoingInCircles(noNetwork, 0, furthestByte = 500))
    }

    @Test
    fun `a UIDT job continues from the partial file's length`() {
        val partial = tempFolder.newFile("job.bin").apply { writeBytes(ByteArray(700)) }

        assertEquals(700L, UIDTDownloadJobService.resumeStartByte(500, partial.absolutePath))
    }

    @Test
    fun `a UIDT job whose partial file is gone starts over`() {
        assertEquals(0L, UIDTDownloadJobService.resumeStartByte(500, File(tempFolder.root, "gone.bin").absolutePath))
    }

    @Test
    fun `a UIDT job with nothing saved starts from zero even if a file is there`() {
        val stale = tempFolder.newFile("stale.bin").apply { writeBytes(ByteArray(300)) }

        assertEquals(0L, UIDTDownloadJobService.resumeStartByte(0, stale.absolutePath))
    }
}

/** Refuses user-initiated jobs while the app isn't visible, as Android does. */
@Implements(className = "android.app.JobSchedulerImpl")
class ShadowVisibility : ShadowJobScheduler.ShadowJobSchedulerImpl() {
    @Implementation
    override fun schedule(job: JobInfo): Int =
        if (job.isUserInitiated && !isVisible) JobScheduler.RESULT_FAILURE else super.schedule(job)

    @Implementation
    fun getPendingJobReason(@Suppress("UNUSED_PARAMETER") jobId: Int): Int = pendingReason

    companion object {
        var isVisible = true
        var pendingReason = JobScheduler.PENDING_JOB_REASON_CONSTRAINT_CONNECTIVITY
    }
}
