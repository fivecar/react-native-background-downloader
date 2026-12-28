package com.eko

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection

/**
 * Identifies the version of a file that a partial download holds, so that a resume can only
 * append bytes of that same version. Servers may answer a second request with other content
 * (a new release of the file, or ads inserted per request), and bytes of two versions in one
 * file make a corrupt download that nothing else notices.
 *
 * @param header The response header the value came from: ETag or Last-Modified
 * @param value The header's value, sent back as If-Range
 * @param bytesTotal The size of the whole file
 */
data class ResumeValidator(val header: String, val value: String, val bytesTotal: Long) {

  /**
   * Whether a 206 response continues this version at [startByte]. If-Range should already make
   * the server send the whole file when the version changed, but some servers ignore it.
   */
  fun matchesPartialResponse(connection: HttpURLConnection, startByte: Long): Boolean {
    val range = CONTENT_RANGE.find(connection.getHeaderField(HEADER_CONTENT_RANGE) ?: "") ?: return false
    val (rangeStart, rangeTotal) = range.destructured
    val responseValue = connection.getHeaderField(header)

    return rangeStart.toLongOrNull() == startByte &&
      (rangeTotal == UNKNOWN_TOTAL || rangeTotal.toLongOrNull() == bytesTotal) &&
      (responseValue == null || responseValue == value)
  }

  companion object {
    private const val HEADER_ETAG = "ETag"
    private const val HEADER_LAST_MODIFIED = "Last-Modified"
    private const val HEADER_CONTENT_RANGE = "Content-Range"
    private const val UNKNOWN_TOTAL = "*"

    /** "bytes start-end/total" */
    private val CONTENT_RANGE = Regex("""^bytes (\d+)-\d+/(\d+|\*)$""", RegexOption.IGNORE_CASE)

    /**
     * The validator of a full (200) response: its strong ETag, else its Last-Modified date.
     * Null if the download can't be resumed safely:
     * - It has neither. A weak ETag (W/"...") doesn't promise identical bytes, so HTTP doesn't
     *   allow it in If-Range.
     * - Its size is unknown. That's also how a response looks that HttpURLConnection unzips on
     *   the fly, where our position in the file isn't the server's.
     */
    fun fromResponse(connection: HttpURLConnection): ResumeValidator? {
      val bytesTotal = connection.contentLengthLong
      val strongETag = connection.getHeaderField(HEADER_ETAG)?.takeIf { it.startsWith("\"") }
      val lastModified = connection.getHeaderField(HEADER_LAST_MODIFIED)?.takeIf { it.isNotBlank() }

      return when {
        bytesTotal <= 0 -> null
        strongETag != null -> ResumeValidator(HEADER_ETAG, strongETag, bytesTotal)
        lastModified != null -> ResumeValidator(HEADER_LAST_MODIFIED, lastModified, bytesTotal)
        else -> null
      }
    }
  }
}

/**
 * Keeps the [ResumeValidator] of each partial file on disk. It's keyed by the file rather than
 * carried along with the download's state, so every way to resume finds it: after a pause, a job
 * that the system stopped, or the death of the process.
 */
class ResumeValidatorStore(context: Context) {

  private val preferences: SharedPreferences =
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  fun load(destination: String): ResumeValidator? {
    val json = preferences.getString(destination, null) ?: return null
    return try {
      JSONObject(json).run {
        ResumeValidator(getString(KEY_HEADER), getString(KEY_VALUE), getLong(KEY_BYTES_TOTAL))
      }
    } catch (e: JSONException) {
      RNBackgroundDownloaderModuleImpl.logW(TAG, "Ignoring unreadable resume validator for $destination: ${e.message}")
      null
    }
  }

  /** Saves synchronously: the validator has to be on disk before the bytes it describes. */
  fun save(destination: String, validator: ResumeValidator?) {
    if (validator == null) {
      remove(destination)
      return
    }
    val json = JSONObject()
      .put(KEY_HEADER, validator.header)
      .put(KEY_VALUE, validator.value)
      .put(KEY_BYTES_TOTAL, validator.bytesTotal)
    preferences.edit().putString(destination, json.toString()).commit()
  }

  fun remove(destination: String) {
    if (preferences.contains(destination)) {
      preferences.edit().remove(destination).commit()
    }
  }

  /** Drops the validators of partial files that were deleted without this store knowing. */
  fun removeOrphans() {
    val orphans = preferences.all.keys.filter { !File(it).exists() }
    if (orphans.isNotEmpty()) {
      preferences.edit().apply { orphans.forEach { remove(it) } }.commit()
    }
  }

  companion object {
    private const val TAG = "ResumeValidatorStore"
    private const val PREFS_NAME = "rnbd_resume_validators"
    private const val KEY_HEADER = "header"
    private const val KEY_VALUE = "value"
    private const val KEY_BYTES_TOTAL = "bytesTotal"
  }
}
