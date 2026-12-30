# Platform Notes

Platform-specific information, requirements, and troubleshooting for `@fivecar/react-native-background-downloader`.

## Table of Contents

- [iOS Notes](#ios-notes)
- [Android Notes](#android-notes)
- [Google Play Console Declaration](#google-play-console-declaration)
- [Proguard Rules](#proguard-rules)

---

## iOS Notes

### Background Session Handling

iOS uses `NSURLSession` with background configuration. Downloads continue even after your app is terminated **by the OS** (e.g. due to memory pressure). When your app is relaunched, you can reconnect to these downloads using `getExistingDownloadTasks()`.

### Force-Kill Limitation

> **Important:** If the user explicitly **force-kills** the app via the iOS App Switcher (swipe up to dismiss), iOS immediately cancels all `NSURLSession` background tasks. This is an [intentional iOS system behaviour](https://developer.apple.com/documentation/foundation/url_loading_system/downloading_files_in_the_background) and cannot be overridden by any third-party library.
>
> In short:
> - App sent to background (home button / swipe home) → downloads **continue** ✅
> - App terminated by the OS (memory pressure, system reboot) → downloads **continue** ✅
> - App **force-killed** by the user via App Switcher → downloads **stop** ❌
>
> If continuous background downloading is critical regardless of force-kill, consider scheduling a silent push notification to wake the app after it is relaunched, then reconnect to the task with `getExistingDownloadTasks()` to capture any progress that occurred before the kill.

### AppDelegate Setup Required

You must implement `handleEventsForBackgroundURLSession` in your AppDelegate for background downloads to work properly. See the [Installation guide](../README.md#ios---extra-mandatory-step) for details.

### Max Parallel Downloads

You can configure the maximum number of simultaneous connections per host using `setConfig({ maxParallelDownloads: 8 })`. Default is 4.

### Updating Headers on Paused Downloads

Use `task.setDownloadParams()` to update headers while a task is paused. This is useful when auth tokens expire while a download is paused - you can refresh the token and update headers before resuming without restarting the download from scratch.

See the [Updating headers on paused downloads](../README.md#-usage) section in the README for usage examples.

---

## Android Notes

### Pause/Resume Implementation

Pause/resume on Android uses HTTP Range headers. A file never ends up with bytes of two versions: the library remembers the file's strong `ETag`, or else its `Last-Modified` date, sends it as `If-Range`, and checks the answer. The download restarts from the beginning if

- the file has changed on the server since,
- the server sends neither header, or no `Content-Length`, or
- the server doesn't support range requests.

Servers that build each response anew, e.g. to insert ads, often fall under the first two. The same rules apply when the library continues a download by itself: after a lost connection, and when the system stops a download and starts it again, e.g. because Wi-Fi was lost.

After a lost connection, the library tries again up to 5 times (after 1, 2, 4, 8 and 15 seconds), and counts from the start again whenever an attempt gets further than all before it. Then the download fails.

### Which mechanism runs a download

Android has three of them, and the library picks per download:

| Android version | Mechanism | Notes |
| --- | --- | --- |
| 16+ (API 36) | UIDT job | `DownloadManager` rejects app-specific external paths there |
| 14-15 (API 34-35) | UIDT job, falling back to `DownloadManager` | The job can only be scheduled while the app is visible, so a download started from the background runs through `DownloadManager` instead |
| 13 and below | `DownloadManager`, falling back to the foreground service | The service also takes over when `DownloadManager` refuses the destination path |

**Downloads started in the background on Android 14 and later:** Android refuses a UIDT job then, and usually the foreground service too. If `DownloadManager` can't take the download either, it runs as an ordinary job. Android gives such a job about 10 minutes at a time, and if the app isn't used much, only every few hours, unless the phone is charging. So a large file can take a day or more. Once your app is visible, the library turns waiting ones into UIDT jobs. A file that has to start over each time, because the server can't resume it, fails as soon as a run gets less far than one before it; `getExistingDownloadTasks()` returns it as paused at the next launch.

A UIDT job is not subject to App Standby quotas, keeps running when the app is backgrounded, and is the only path where the library manages the download's notification, so notification grouping only applies to downloads that run as jobs. A download that you resume while the app is visible resumes as a UIDT job on Android 14+, whichever mechanism started it.

### Max parallel downloads on Android

`setConfig({ maxParallelDownloads: N })` (default 4) limits how many downloads the library's own foreground service transfers at once. The others wait for one of them to end. Downloads that run as jobs or through `DownloadManager`, which are most of them, aren't limited by it: Android decides how many of those run at once.

### Many concurrent downloads (Android 14+)

Each download on Android 14+ is scheduled as its own `JobScheduler` job, and Android allows an app at most 150 pending jobs across the whole process - a quota shared with WorkManager and any other library that schedules jobs. When a batch of downloads would exhaust it, the library keeps headroom for the rest of the app and routes the remaining downloads through the foreground service instead, which has no such limit on Android 14. On Android 15 and later, the system allows that service 6 hours a day in the background and ends the app's process after that. Those downloads still run; they just don't get a user-initiated data transfer job's scheduling privileges. If you regularly start hundreds of downloads at once, queue them in your app rather than starting them all at the same time.

### Uploads in the background (Android 14+)

Android cuts an app's network a few seconds after it leaves the foreground. Each upload therefore gets a user-initiated data transfer job, which keeps the network up until the upload has ended and you have called `completeHandler(id)`, or for 25 seconds after its end at the latest. Call it in both `done` and `error`, as on iOS.

### Foreground Service

On Android 13 and below, the library uses a Foreground Service for pause/resume functionality and for files that `DownloadManager` can't take. On Android 14 and later, jobs do that, and the service is only a fallback. This requires:
- `FOREGROUND_SERVICE` permission (automatically added)
- Notification displayed during downloads

### Handling Redirects

Android's DownloadManager has a built-in redirect limit. If you're downloading from URLs with many redirects (common with podcast URLs, tracking services, CDNs), use the `maxRedirects` option:

```javascript
const task = createDownloadTask({
  id: 'file123',
  url: 'https://example.com/file.mp3',
  destination: `${directories.documents}/file.mp3`,
  maxRedirects: 10, // Follow up to 10 redirects
})
```

Redirects between http and https are followed too. From https to http, that's only the case if your app allows cleartext traffic to that host. Credentials (`Authorization`, `Cookie`, `Proxy-Authorization`) aren't sent on to another host, or after a redirect to http.

### Roaming

`isAllowedOverRoaming: false` only has an effect while `DownloadManager` runs the download. That's not the case on Android 16 and later, for files in your app's internal storage, and after a pause.

### Slow-Responding URLs

The library automatically includes connection timeout improvements for slow-responding URLs. By default, the following headers are added to the requests that `DownloadManager` makes:

- `Connection: keep-alive` - Keeps the connection open for better handling
- `Keep-Alive: timeout=600, max=1000` - Sets a 10-minute keep-alive timeout
- `User-Agent: ReactNative-BackgroundDownloader/3.2.6` - Proper user agent for better server compatibility

You can override these headers by providing your own in the `headers` option.

---

## Google Play Console Declaration

The library's manifest adds the permission `FOREGROUND_SERVICE_DATA_SYNC`. If your app targets Android 14 or later, Google Play asks you to declare what you use it for. You can do that, or remove the permission.

**To declare it,** go to **App content** → **Foreground service permissions** in the Play Console, and choose the task that fits for data sync, for example the upload or download of files. Google also asks for a description, what happens if the task is interrupted or starts later, and a video. See [Google's help page](https://support.google.com/googleplay/android-developer/answer/13392821).

**To remove it** (v4.7.0 or later), add this to your app's `AndroidManifest.xml`:

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" tools:node="remove" />
```

The `<manifest>` element needs `xmlns:tools="http://schemas.android.com/tools"` for that. With Expo, add this to `app.json` instead:

```json
"android": { "blockedPermissions": ["android.permission.FOREGROUND_SERVICE_DATA_SYNC"] }
```

Google Play then shouldn't ask for the data sync declaration any more. If your app has other foreground service permissions, you still declare those.

Only remove this one permission. `FOREGROUND_SERVICE` and the service's `foregroundServiceType` have to stay: without them, Android can end your app when the service starts, also on Android 13 and below.

Without the permission, the library doesn't start its foreground service on Android 14 and later, where jobs do its work, pause and resume included. On Android 13 and below nothing changes, since the permission doesn't exist there. What you give up on 14 and later:

- A download that starts while your app is in the background, and that `DownloadManager` can't take, runs as an ordinary job, even when Android would have allowed the service, e.g. while your app plays audio. It may start later.
- Downloads over the [limit for jobs](#many-concurrent-downloads-android-14) only go on for as long as Android leaves your app's process alone.

With an earlier version of the library, downloads that start in the background would run without any protection, and could be cut off.

**User-initiated jobs:** on Android 14 and later, the library uses them for downloads while your app is visible. Google Play [only allows them](https://support.google.com/googleplay/android-developer/answer/13315670) for transfers that the user has started. Keep that in mind if your app downloads files by itself.

---

## Proguard Rules

The library brings its own rules (`android/consumer-rules.pro`), so your app needs none.

---

## Troubleshooting

### Download stuck in "pending" state (Android)

This can happen with slow-responding servers. Try:
- Enable debug logs to see what's happening: `setConfig({ isLogsEnabled: true })`
- Check if the server supports the download URL
- Increase timeout by setting custom headers

### Downloads not resuming after app restart

Make sure to call `getExistingDownloadTasks()` at app startup and re-attach your callbacks. The task IDs you provide are used to identify downloads across restarts.

### Google Play Console asking about Foreground Service

See the [Google Play Console Declaration](#google-play-console-declaration) section above.

### TypeToken errors in release builds (Android)

Update the library to 4.6.0 or later, which brings the [Proguard rules](#proguard-rules) with it.
