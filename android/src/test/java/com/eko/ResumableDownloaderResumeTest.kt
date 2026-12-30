package com.eko

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A resumed download must never hold bytes of two versions of a file. The server here is a small
 * file server whose file changes between the first request and the resume.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ResumableDownloaderResumeTest {

  @get:Rule
  val tempFolder = TemporaryFolder()

  private val context: Context get() = ApplicationProvider.getApplicationContext()
  private val server = MockWebServer()
  private val requests = CopyOnWriteArrayList<RecordedRequest>()
  private lateinit var destination: File
  private lateinit var downloader: ResumableDownloader

  /** What the server has at its one URL. */
  private class Version(
    fill: Char,
    size: Int = FILE_SIZE,
    val eTag: String? = null,
    val lastModified: String? = null
  ) {
    val bytes = ByteArray(size) { fill.code.toByte() }
  }

  @Volatile private lateinit var served: Version
  @Volatile private var honorsIfRange = true
  @Volatile private var isThrottled = true
  @Volatile private var sendsLength = true
  /** The most bytes that a 206 response covers, even if the file goes on after them */
  @Volatile private var maxPartSize = Int.MAX_VALUE
  /** How far before the requested position a 206 response starts */
  @Volatile private var partOffset = 0
  @Volatile private var saysTotalInPart = true

  @Before
  fun setUp() {
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        requests.add(request)
        return respond(request)
      }
    }
    server.start()
    destination = File(tempFolder.root, "episode.mp3")
    downloader = newDownloader()
  }

  @After
  fun tearDown() {
    server.shutdown()
  }

  private fun newDownloader() = ResumableDownloader(ResumeValidatorStore(context)).apply {
    networkRetryDelaysMs = longArrayOf(10, 10, 10)
  }

  private fun respond(request: RecordedRequest): MockResponse {
    val version = served
    val response = MockResponse()
    version.eTag?.let { response.setHeader("ETag", it) }
    version.lastModified?.let { response.setHeader("Last-Modified", it) }

    val start = request.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()?.minus(partOffset)
    val ifRange = request.getHeader("If-Range")
    val isSameVersion = ifRange == null || ifRange == version.eTag || ifRange == version.lastModified
    if (start == null || (honorsIfRange && !isSameVersion)) {
      if (sendsLength) {
        response.setBody(Buffer().write(version.bytes))
      } else {
        response.setChunkedBody(Buffer().write(version.bytes), CHUNK_SIZE)
      }
      if (isThrottled) {
        response.throttleBody(CHUNK_SIZE.toLong(), 100, TimeUnit.MILLISECONDS)
      }
      return response
    }
    if (start >= version.bytes.size) {
      return response.setResponseCode(416).setHeader("Content-Range", "bytes */${version.bytes.size}")
    }
    val size = minOf(version.bytes.size - start, maxPartSize)
    return response
      .setResponseCode(206)
      .setHeader("Content-Range", "bytes $start-${start + size - 1}/${if (saysTotalInPart) version.bytes.size else "*"}")
      .setBody(Buffer().write(version.bytes, start, size))
  }

  private class Outcome : ResumableDownloader.DownloadListener {
    val reachedHalf = CountDownLatch(1)
    val ended = CountDownLatch(1)
    @Volatile var error: String? = null
    @Volatile var bytes: Pair<Long, Long>? = null

    override fun onBegin(id: String, expectedBytes: Long, headers: Map<String, String>) = Unit
    override fun onProgress(id: String, bytesDownloaded: Long, bytesTotal: Long) {
      if (bytesDownloaded >= FILE_SIZE / 2) reachedHalf.countDown()
    }
    override fun onComplete(id: String, location: String, bytesDownloaded: Long, bytesTotal: Long) {
      bytes = Pair(bytesDownloaded, bytesTotal)
      ended.countDown()
    }
    override fun onError(id: String, error: String, errorCode: Int) {
      this.error = error
      ended.countDown()
    }
  }

  private fun start(listener: ResumableDownloader.DownloadListener, startByte: Long = 0, totalBytes: Long = -1) {
    downloader.startDownload(
      id = ID,
      url = server.url("/episode.mp3").toString(),
      destination = destination.path,
      headers = emptyMap(),
      listener = listener,
      startByte = startByte,
      totalBytes = totalBytes,
      isAllowedOverMetered = true
    )
  }

  /** Downloads the first half of [version], then pauses. Returns the number of bytes on disk. */
  private fun downloadHalfOf(version: Version): Long {
    served = version
    val outcome = Outcome()
    start(outcome)
    assertTrue("the first half never arrived", outcome.reachedHalf.await(10, TimeUnit.SECONDS))
    val transfer = downloader.getState(ID)!!.thread!!
    downloader.pause(ID)
    transfer.join(TimeUnit.SECONDS.toMillis(5))
    assertTrue("nothing left to resume", destination.length() < version.bytes.size)
    isThrottled = false
    return destination.length()
  }

  private fun resumeAndFinish() {
    val outcome = Outcome()
    assertTrue(downloader.resume(ID, outcome))
    finish(outcome)
  }

  private fun finish(outcome: Outcome) {
    assertTrue("the download never ended", outcome.ended.await(10, TimeUnit.SECONDS))
    assertNull(outcome.error)
    val bytesTotal = if (sendsLength) destination.length() else -1L
    assertEquals(Pair(destination.length(), bytesTotal), outcome.bytes)
  }

  private fun assertHolds(version: Version) = assertArrayEquals(version.bytes, destination.readBytes())

  @Test
  fun `an unchanged file continues where it stopped`() {
    val version = Version('a', eTag = "\"v1\"")
    val partialSize = downloadHalfOf(version)

    resumeAndFinish()

    assertHolds(version)
    assertEquals(2, requests.size)
    assertEquals("bytes=$partialSize-", requests[1].getHeader("Range"))
    assertEquals("\"v1\"", requests[1].getHeader("If-Range"))
  }

  @Test
  fun `nothing is written once pause has returned`() {
    isThrottled = false
    served = Version('a', size = 200 * CHUNK_SIZE, eTag = "\"v1\"")
    repeat(20) {
      val outcome = Outcome()
      start(outcome)
      val state = downloader.getState(ID)!!
      assertTrue(outcome.reachedHalf.await(10, TimeUnit.SECONDS))
      downloader.pause(ID)

      assertEquals(state.bytesDownloaded.get(), destination.length())
      downloader.cancel(ID)
    }
  }

  @Test
  fun `a download started again under the same ID gets a session of its own`() {
    served = Version('a', eTag = "\"v1\"")
    start(Outcome())
    val first = downloader.getState(ID)!!.sessionId.get()
    downloader.cancel(ID)
    start(Outcome())

    // Otherwise a transfer of the first one that is still ending could go on with the second
    assertNotEquals(first, downloader.getState(ID)!!.sessionId.get())
    downloader.cancel(ID)
  }

  @Test
  fun `a changed file starts over`() {
    downloadHalfOf(Version('a', eTag = "\"v1\""))
    val changed = Version('b', size = FILE_SIZE + 1000, eTag = "\"v2\"")
    served = changed

    resumeAndFinish()

    assertHolds(changed)
  }

  @Test
  fun `the modification date stands in for a missing or weak ETag`() {
    val version = Version('a', eTag = "W/\"v1\"", lastModified = MONDAY)
    downloadHalfOf(version)

    resumeAndFinish()

    assertHolds(version)
    assertEquals(MONDAY, requests[1].getHeader("If-Range"))
  }

  @Test
  fun `without a validator the file starts over`() {
    downloadHalfOf(Version('a', eTag = "W/\"v1\""))
    val changed = Version('b')
    served = changed

    resumeAndFinish()

    assertHolds(changed)
    assertNull(requests[1].getHeader("Range"))
  }

  @Test
  fun `a server that ignores If-Range and has a file of another size starts over`() {
    honorsIfRange = false
    downloadHalfOf(Version('a', eTag = "\"v1\""))
    val changed = Version('b', size = FILE_SIZE + 1000)
    served = changed

    resumeAndFinish()

    assertHolds(changed)
    assertEquals(3, requests.size)
  }

  @Test
  fun `a server that ignores If-Range and names another version starts over`() {
    honorsIfRange = false
    downloadHalfOf(Version('a', lastModified = MONDAY))
    val changed = Version('b', lastModified = TUESDAY)
    served = changed

    resumeAndFinish()

    assertHolds(changed)
  }

  @Test
  fun `an answer from another position starts over`() {
    val version = Version('a', eTag = "\"v1\"")
    downloadHalfOf(version)
    partOffset = 100

    resumeAndFinish()

    assertHolds(version)
  }

  @Test
  fun `the size of an older version doesn't count`() {
    val version = Version('a', eTag = "\"v1\"")
    val partialSize = downloadHalfOf(version)

    // A job that is started again still has the size from when it was scheduled. If the server
    // doesn't repeat it, the size of the version that we have counts
    saysTotalInPart = false
    downloader = newDownloader()
    val outcome = Outcome()
    start(outcome, startByte = partialSize, totalBytes = partialSize)
    finish(outcome)

    assertHolds(version)
  }

  @Test
  fun `a range the server no longer has starts over`() {
    honorsIfRange = false
    downloadHalfOf(Version('a', eTag = "\"v1\""))
    val shorter = Version('b', size = 1000, eTag = "\"v2\"")
    served = shorter

    resumeAndFinish()

    assertHolds(shorter)
  }

  @Test
  fun `a file of unknown size starts over`() {
    sendsLength = false
    val version = Version('a', eTag = "\"v1\"")
    downloadHalfOf(version)

    resumeAndFinish()

    assertHolds(version)
    assertNull(requests[1].getHeader("Range"))
  }

  @Test
  fun `an answer with only a part of the rest isn't the end`() {
    val version = Version('a', eTag = "\"v1\"")
    downloadHalfOf(version)
    maxPartSize = CHUNK_SIZE

    resumeAndFinish()

    assertHolds(version)
  }

  @Test
  fun `a new process resumes the same version`() {
    val version = Version('a', eTag = "\"v1\"")
    val partialSize = downloadHalfOf(version)

    downloader = newDownloader()
    val outcome = Outcome()
    start(outcome, startByte = partialSize)
    finish(outcome)

    assertHolds(version)
    assertEquals("\"v1\"", requests[1].getHeader("If-Range"))
  }

  @Test
  fun `a new process doesn't resume another version`() {
    val partialSize = downloadHalfOf(Version('a', eTag = "\"v1\""))
    val changed = Version('b', eTag = "\"v2\"")
    served = changed

    downloader = newDownloader()
    val outcome = Outcome()
    start(outcome, startByte = partialSize)
    finish(outcome)

    assertHolds(changed)
  }

  @Test
  fun `bytes written but not counted aren't written twice`() {
    val version = Version('a', eTag = "\"v1\"")
    val partialSize = downloadHalfOf(version)

    downloader = newDownloader()
    val outcome = Outcome()
    start(outcome, startByte = partialSize - 100)
    finish(outcome)

    assertHolds(version)
  }

  @Test
  fun `a partial file that is gone starts over`() {
    val version = Version('a', eTag = "\"v1\"")
    downloadHalfOf(version)
    destination.delete()

    resumeAndFinish()

    assertHolds(version)
  }

  @Test
  fun `nothing is kept once a download has finished`() {
    downloadHalfOf(Version('a', eTag = "\"v1\""))

    resumeAndFinish()

    assertNull(ResumeValidatorStore(context).load(destination.path))
  }

  @Test
  fun `validators of deleted files are dropped`() {
    downloadHalfOf(Version('a', eTag = "\"v1\""))
    val store = ResumeValidatorStore(context)

    store.removeOrphans()
    assertEquals("\"v1\"", store.load(destination.path)?.value)

    destination.delete()
    store.removeOrphans()
    assertNull(store.load(destination.path))
  }

  private companion object {
    const val ID = "episode"
    const val CHUNK_SIZE = 16 * 1024
    const val FILE_SIZE = 10 * CHUNK_SIZE
    const val MONDAY = "Mon, 07 Dec 2026 10:00:00 GMT"
    const val TUESDAY = "Tue, 08 Dec 2026 10:00:00 GMT"
  }
}
