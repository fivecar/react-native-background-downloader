package com.eko

import android.app.Activity
import android.app.job.JobScheduler
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VisibleActivity : Activity()

/**
 * Downloads as user-initiated jobs, with Wi-Fi going away and coming back. Runs on an emulator,
 * which has unmetered Wi-Fi and mobile data, and needs server.mjs on the computer.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class MeteredNetworkTest {

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context: Context = instrumentation.targetContext
  private val connectivityManager =
    context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
  private val destination = File(context.filesDir, "download.bin")
  private lateinit var activity: ActivityScenario<VisibleActivity>

  private val halfway = CountDownLatch(1)
  private val ended = CountDownLatch(1)
  @Volatile private var error: String? = null

  private val listener = object : ResumableDownloader.DownloadListener {
    override fun onBegin(id: String, expectedBytes: Long, headers: Map<String, String>) = Unit
    override fun onProgress(id: String, bytesDownloaded: Long, bytesTotal: Long) {
      if (bytesDownloaded >= bytesTotal / 2) halfway.countDown()
    }
    override fun onComplete(id: String, location: String, bytesDownloaded: Long, bytesTotal: Long) = ended.countDown()
    override fun onError(id: String, error: String, errorCode: Int) {
      this@MeteredNetworkTest.error = "$error ($errorCode)"
      ended.countDown()
    }
  }

  @Before
  fun setUp() {
    setWifi(true)
    askServer("/reset")
    UIDTDownloadJobService.downloadListener = listener
    // User-initiated jobs can only be scheduled while the app is visible
    activity = ActivityScenario.launch(VisibleActivity::class.java)
  }

  @After
  fun tearDown() {
    UIDTDownloadJobService.cancelJob(context, ID)
    activity.close()
    setWifi(true)
  }

  private fun shell(command: String) {
    ParcelFileDescriptor.AutoCloseInputStream(
      instrumentation.uiAutomation.executeShellCommand(command)
    ).use { it.readBytes() }
  }

  private fun waitUntil(what: String, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + NETWORK_TIMEOUT_MS
    while (!condition()) {
      assertTrue(what, System.currentTimeMillis() < deadline)
      Thread.sleep(200)
    }
  }

  private fun setWifi(isOn: Boolean) {
    shell("svc wifi ${if (isOn) "enable" else "disable"}")
    waitUntil("the network never changed") {
      val capabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
      capabilities != null &&
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == isOn
    }
  }

  private fun askServer(path: String): String {
    var answer: String? = null
    waitUntil("the server doesn't answer; is server.mjs running?") {
      try {
        answer = URL("$SERVER$path").readText()
      } catch (e: IOException) {
        // The network has just changed
      }
      answer != null
    }
    return answer!!
  }

  private fun requests() = JSONArray(askServer("/requests"))

  private fun download(
    isAllowedOverMetered: Boolean,
    isUserInitiated: Boolean = true,
    path: String = "/file"
  ) {
    val isScheduled = UIDTDownloadJobService.scheduleDownload(
      context = context,
      configId = ID,
      url = "$SERVER$path",
      destination = destination.path,
      headers = emptyMap(),
      isAllowedOverMetered = isAllowedOverMetered,
      isUserInitiated = isUserInitiated
    )
    assertTrue(isScheduled)
  }

  private fun assertFinishedWith(version: Char) {
    assertTrue("the download never ended", ended.await(DOWNLOAD_TIMEOUT_S, TimeUnit.SECONDS))
    assertNull(error)
    val content = destination.readBytes()
    assertEquals(FILE_SIZE, content.size)
    assertTrue("the file holds bytes of another version", content.all { it == version.code.toByte() })
  }

  private fun loseWifiHalfway() {
    assertTrue("the download never got halfway", halfway.await(DOWNLOAD_TIMEOUT_S, TimeUnit.SECONDS))
    setWifi(false)
  }

  private fun assertNothingHappensWithoutWifi(requestsBefore: Int) {
    assertFalse("it ended: $error", ended.await(QUIET_S, TimeUnit.SECONDS))
    assertEquals("the server was asked over mobile data", requestsBefore, requests().length())
  }

  @Test
  fun aDownloadWaitsForWifi() {
    setWifi(false)
    download(isAllowedOverMetered = false)
    assertNothingHappensWithoutWifi(requestsBefore = 0)
    assertTrue(UIDTDownloadJobService.isScheduledJob(context, ID))

    setWifi(true)
    assertFinishedWith('a')
  }

  @Test
  fun aRunningDownloadStopsWithWifiAndContinuesWithIt() {
    download(isAllowedOverMetered = false)
    loseWifiHalfway()
    assertNothingHappensWithoutWifi(requestsBefore = 1)

    setWifi(true)
    assertFinishedWith('a')
    assertEquals("\"a\"", requests().getJSONObject(1).getString("ifRange"))
  }

  @Test
  fun aFileThatChangedWhileWaitingIsDownloadedAnew() {
    download(isAllowedOverMetered = false)
    loseWifiHalfway()
    askServer("/change")

    setWifi(true)
    assertFinishedWith('b')
  }

  @Test
  fun aDownloadThatMayUseMobileDataGoesOnWithIt() {
    download(isAllowedOverMetered = true)
    loseWifiHalfway()

    assertFinishedWith('a')
    assertEquals("\"a\"", requests().getJSONObject(1).getString("ifRange"))
  }

  @Test
  fun anOrdinaryJobStartedInTheBackgroundContinuesToo() {
    activity.close()
    download(isAllowedOverMetered = false, isUserInitiated = false)
    loseWifiHalfway()
    assertNothingHappensWithoutWifi(requestsBefore = 1)

    setWifi(true)
    assertFinishedWith('a')
    assertEquals("\"a\"", requests().getJSONObject(1).getString("ifRange"))
  }

  @Test
  fun anOrdinaryJobThatStartsOverInEveryRunIsGivenUp() {
    download(isAllowedOverMetered = true, isUserInitiated = false, path = "/unresumable")
    assertTrue("the download never got halfway", halfway.await(DOWNLOAD_TIMEOUT_S, TimeUnit.SECONDS))
    jobScheduler("timeout")
    waitUntil("the job wasn't scheduled again") {
      jobScheduler("run -f", jobId().toString())
      requests().length() == 2
    }
    waitUntil("the second run never got any data") { destination.length() in 1 until FILE_SIZE / 2 }
    jobScheduler("timeout")

    assertTrue("it went on", ended.await(DOWNLOAD_TIMEOUT_S, TimeUnit.SECONDS))
    assertTrue(error, error!!.contains("start over"))
    waitUntil("the job is still there") { !UIDTDownloadJobService.isScheduledJob(context, ID) }
  }

  private fun jobId(): Int? =
    (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).allPendingJobs.singleOrNull()?.id

  private fun jobScheduler(command: String, jobId: String = "") =
    shell("cmd jobscheduler $command ${context.packageName} $jobId")

  private companion object {
    const val ID = "download"
    /** The computer, as seen from the emulator */
    const val SERVER = "http://10.0.2.2:8123"
    const val FILE_SIZE = 40 * 64 * 1024
    const val NETWORK_TIMEOUT_MS = 60_000L
    const val DOWNLOAD_TIMEOUT_S = 180L
    /** Long enough for the scheduler to start a job that it shouldn't, and for all retries */
    const val QUIET_S = 45L
  }
}
