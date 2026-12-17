package com.grootyfam.riodrive

// Rio Drive Android layer, written for this fork (upstream does not publish
// its Android sources). The patch script replaces the marker below with the
// TauriActivity-related imports found in the generated project, because the
// exact package of TauriActivity depends on the Tauri CLI version.
// __TAURI_IMPORTS__

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.view.WindowManager
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Main activity plus the `@JvmStatic` bridge surface called from Rust via
 * JNI (see app/src-tauri/src). Method names/signatures must match the Rust
 * call sites exactly; scripts/check in RIO-DRIVE.md lists them.
 *
 * Failure contract: methods report failure via false / "" / "[]" / "{}"
 * instead of throwing, except [getSupporterSecret], which deliberately
 * throws when a stored credential cannot be decrypted so Rust never
 * mistakes a corrupted credential for an absent one.
 */
class MainActivity : TauriActivity() {

    /**
     * Implemented in Rust (jni_cache.rs): initializes ndk-context with a
     * global reference to the application context and caches this class
     * for background-thread JNI calls. Called once after super.onCreate.
     */
    private external fun initNdkContext(context: Context)

    override fun onCreate(savedInstanceState: Bundle?) {
        appContext = applicationContext
        activityRef = WeakReference(this)
        installCrashHandler()
        // Do NOT seed Rust's ndk-context before super.onCreate: tao's
        // Rust.onCreate (called from super.onCreate) initializes it inside
        // its own get_or_init, and initialize_android_context panics on a
        // second call, so seeding first aborts the process in
        // Rust.onCreate (emulator smoke test run #10). Seed AFTER super
        // instead: by then tao has either initialized it (our Rust side
        // catches the double-init assert and keeps a global-ref context)
        // or not at all (our seeding is then the initialization that
        // hickory-resolver and the guarded android_context() callers
        // need; without it a background DNS thread panics with
        // "android context was not initialized", run #11). The native
        // library is already loaded by TauriActivity at this point.
        super.onCreate(savedInstanceState)
        try {
            initNdkContext(applicationContext)
        } catch (_: Throwable) {
            // The WebView-thread setup callback in Rust is the fallback
            // initializer; a missing native symbol must not block startup.
        }
        showPreviousCrashIfAny()
        applyPrivacyScreen()
        requestNotificationPermissionIfNeeded()
        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        activityRef = WeakReference(this)
        applyPrivacyScreen()
        // TODO(Rio Drive): enforce the biometric-lock timeout here once the
        // frontend exposes a lock state; configurePrivacy only stores it.
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_DEVICE_CREDENTIAL) {
            authResult.set(resultCode == Activity.RESULT_OK)
            authLatch?.countDown()
        }
    }

    /**
     * Last-resort crash recorder: writes the stack trace to
     * filesDir/crash-terakhir.txt (app-private storage, never sent
     * anywhere) so the next launch can show what actually failed
     * instead of a silent force close. The previous handler still runs,
     * so Android's normal crash behaviour is unchanged.
     */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val file = File(filesDir, CRASH_FILE)
                file.writeText(
                    "Rio Drive crash ${java.util.Date()}\n" +
                        "Thread: ${thread.name}\n\n" +
                        error.stackTraceToString()
                )
            } catch (_: Exception) {
                // Recording must never mask the original crash.
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun showPreviousCrashIfAny() {
        val file = File(filesDir, CRASH_FILE)
        if (!file.isFile) return
        val report = try {
            file.readText()
        } catch (_: Exception) {
            return
        }
        if (report.isBlank()) return
        AlertDialog.Builder(this)
            .setTitle("Rio Drive sebelumnya crash")
            .setMessage(report.take(1500))
            .setPositiveButton("OK") { _, _ -> file.delete() }
            .setCancelable(false)
            .show()
    }

    private fun applyPrivacyScreen() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_PRIVACY_SCREEN, false)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    /** Copy files shared into the app into cache and remember uri -> path. */
    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { uris.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
            }
            else -> return
        }
        if (uris.isEmpty()) return
        Thread {
            var cached = 0
            for (uri in uris) {
                val path = copyUriToCache(this, uri)
                if (path.isNotEmpty()) {
                    rememberCachedFile(uri.toString(), path)
                    cached++
                }
            }
            if (cached > 0) shareCount.addAndGet(cached)
        }.start()
    }

    companion object {
        private const val PREFS = "rio_drive"
        private const val CRASH_FILE = "crash-terakhir.txt"
        private const val SECRET_PREFS = "rio_drive_secrets"
        private const val KEY_ALIAS = "rio-drive-secret-v1"
        private const val KEY_PRIVACY_SCREEN = "privacy_screen"
        private const val KEY_BIOMETRIC_LOCK = "biometric_lock"
        private const val KEY_LOCK_TIMEOUT_MIN = "lock_timeout_min"
        private const val KEY_CACHED_FILES = "cached_files_json"
        private const val REQUEST_DEVICE_CREDENTIAL = 4101
        private const val REQUEST_NOTIFICATIONS = 4102

        @Volatile
        private var appContext: Context? = null

        @Volatile
        private var activityRef: WeakReference<Activity>? = null

        private val shareCount = AtomicInteger(0)
        private val pendingTransferAction = AtomicReference("")
        private val authResult = AtomicReference(false)

        @Volatile
        private var authLatch: CountDownLatch? = null

        /** Called by UploadForegroundService notification actions. */
        @JvmStatic
        fun setPendingTransferAction(action: String) {
            pendingTransferAction.set(action)
        }

        private fun context(): Context? = appContext

        private fun prefs(): android.content.SharedPreferences? =
            context()?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        // ------------------------------------------------------------------
        // Secure secret storage (AndroidKeyStore AES-GCM + ciphertext prefs)
        // ------------------------------------------------------------------

        private fun secretKey(): SecretKey {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            return generator.generateKey()
        }

        private fun accountKey(account: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(account.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        /**
         * Returns "" when no secret is stored. Throws when a stored secret
         * exists but cannot be decrypted (Rust relies on this distinction).
         */
        @JvmStatic
        fun getSupporterSecret(account: String): String {
            val ctx = context() ?: return ""
            val stored = ctx.getSharedPreferences(SECRET_PREFS, Context.MODE_PRIVATE)
                .getString(accountKey(account), null) ?: return ""
            val raw = Base64.decode(stored, Base64.NO_WRAP)
            require(raw.size > 12) { "Stored credential is corrupted" }
            val iv = raw.copyOfRange(0, 12)
            val ciphertext = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }

        @JvmStatic
        fun putSupporterSecret(account: String, secret: String): Boolean {
            val ctx = context() ?: return false
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, secretKey())
                val combined = cipher.iv + cipher.doFinal(secret.toByteArray(Charsets.UTF_8))
                ctx.getSharedPreferences(SECRET_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(accountKey(account), Base64.encodeToString(combined, Base64.NO_WRAP))
                    .commit()
            } catch (_: Exception) {
                false
            }
        }

        @JvmStatic
        fun deleteSupporterSecret(account: String): Boolean {
            val ctx = context() ?: return false
            return ctx.getSharedPreferences(SECRET_PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(accountKey(account))
                .commit()
        }

        // ------------------------------------------------------------------
        // Device authentication / privacy
        // ------------------------------------------------------------------

        @JvmStatic
        fun isDeviceAuthenticationAvailable(): Boolean {
            val ctx = context() ?: return false
            val keyguard = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            return keyguard?.isDeviceSecure == true
        }

        /**
         * Blocks the calling (background) thread until the device-credential
         * prompt finishes. Returns false when unavailable or cancelled.
         */
        @JvmStatic
        fun authenticateForSensitiveAction(reason: String): Boolean {
            val activity = activityRef?.get() ?: return false
            val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                ?: return false
            if (!keyguard.isDeviceSecure) return false
            val intent = keyguard.createConfirmDeviceCredentialIntent("Rio Drive", reason)
                ?: return false
            val latch = CountDownLatch(1)
            authLatch = latch
            authResult.set(false)
            activity.runOnUiThread {
                try {
                    @Suppress("DEPRECATION")
                    activity.startActivityForResult(intent, REQUEST_DEVICE_CREDENTIAL)
                } catch (_: Exception) {
                    latch.countDown()
                }
            }
            val finished = try {
                latch.await(120, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                false
            }
            authLatch = null
            return finished && authResult.get()
        }

        @JvmStatic
        fun configurePrivacy(biometricLock: Boolean, privacyScreen: Boolean, timeoutMinutes: Int): Boolean {
            val editor = prefs()?.edit() ?: return false
            editor.putBoolean(KEY_BIOMETRIC_LOCK, biometricLock)
                .putBoolean(KEY_PRIVACY_SCREEN, privacyScreen)
                .putInt(KEY_LOCK_TIMEOUT_MIN, timeoutMinutes.coerceIn(0, 240))
                .apply()
            activityRef?.get()?.let { activity ->
                activity.runOnUiThread {
                    if (privacyScreen) {
                        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    } else {
                        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                }
            }
            return true
        }

        // ------------------------------------------------------------------
        // Network / transfer environment
        // ------------------------------------------------------------------

        private fun activeCapabilities(): NetworkCapabilities? {
            val ctx = context() ?: return null
            val manager = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val network = manager.activeNetwork ?: return null
            return manager.getNetworkCapabilities(network)
        }

        @JvmStatic
        fun isNetworkAvailable(): Boolean =
            activeCapabilities()?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

        @JvmStatic
        fun getTransferEnvironmentJson(): String {
            val ctx = context()
            val caps = activeCapabilities()
            val battery = ctx?.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val power = ctx?.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val freeBytes = try {
                val stat = StatFs(ctx?.filesDir?.absolutePath ?: "/data")
                stat.availableBytes
            } catch (_: Exception) {
                0L
            }
            val json = JSONObject()
            json.put("connected", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
            json.put("wifi", caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
            json.put("metered", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true)
            json.put(
                "roaming",
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) != true,
            )
            json.put("charging", battery?.isCharging == true)
            val level = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            json.put("batteryLow", level in 0..15 && battery?.isCharging != true)
            json.put("storageLow", freeBytes in 1 until 256L * 1024 * 1024)
            json.put("freeBytes", freeBytes)
            json.put("powerSaveMode", power?.isPowerSaveMode == true)
            json.put("backgroundRestricted", false)
            json.put(
                "isTelevision",
                ctx?.packageManager?.hasSystemFeature(PackageManager.FEATURE_LEANBACK) == true,
            )
            return json.toString()
        }

        @JvmStatic
        fun configureTransferRecovery(
            wifiOnly: Boolean,
            allowRoaming: Boolean,
            requireCharging: Boolean,
            pauseOnLowBattery: Boolean,
        ) {
            // Stored for the transfer layer; enforcement lives in Rust, which
            // reads getTransferEnvironmentJson. TODO(Rio Drive): mirror these
            // into the foreground-service notification policy.
            prefs()?.edit()
                ?.putBoolean("transfer_wifi_only", wifiOnly)
                ?.putBoolean("transfer_allow_roaming", allowRoaming)
                ?.putBoolean("transfer_require_charging", requireCharging)
                ?.putBoolean("transfer_pause_low_battery", pauseOnLowBattery)
                ?.apply()
        }

        // ------------------------------------------------------------------
        // Cached shared files / content URIs
        // ------------------------------------------------------------------

        private fun cachedFiles(): JSONObject {
            val raw = prefs()?.getString(KEY_CACHED_FILES, null) ?: return JSONObject()
            return try {
                JSONObject(raw)
            } catch (_: Exception) {
                JSONObject()
            }
        }

        private fun rememberCachedFile(uri: String, path: String) {
            val map = cachedFiles()
            map.put(uri, path)
            prefs()?.edit()?.putString(KEY_CACHED_FILES, map.toString())?.apply()
        }

        @JvmStatic
        fun getCachedPath(rawPath: String): String {
            val path = cachedFiles().optString(rawPath, "")
            return if (path.isNotEmpty() && File(path).isFile) path else ""
        }

        @JvmStatic
        fun getLocalFileFromUri(rawPath: String): String {
            val ctx = context() ?: return ""
            val cached = getCachedPath(rawPath)
            if (cached.isNotEmpty()) return cached
            val uri = try {
                Uri.parse(rawPath)
            } catch (_: Exception) {
                return ""
            }
            val path = copyUriToCache(ctx, uri)
            if (path.isNotEmpty()) rememberCachedFile(rawPath, path)
            return path
        }

        private fun copyUriToCache(ctx: Context, uri: Uri): String {
            return try {
                val name = queryDisplayName(ctx, uri) ?: "shared-file"
                val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val dir = File(ctx.cacheDir, "uri-cache").apply { mkdirs() }
                val digest = MessageDigest.getInstance("SHA-256")
                    .digest(uri.toString().toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                    .take(16)
                val target = File(dir, "$digest-$safeName")
                if (target.isFile && target.length() > 0) return target.absolutePath
                val input = ctx.contentResolver.openInputStream(uri) ?: return ""
                input.use { stream ->
                    target.outputStream().use { output -> stream.copyTo(output) }
                }
                if (target.length() > 0) target.absolutePath else ""
            } catch (_: Exception) {
                ""
            }
        }

        private fun queryDisplayName(ctx: Context, uri: Uri): String? {
            return try {
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (index >= 0) cursor.getString(index) else null
                        } else {
                            null
                        }
                    }
            } catch (_: Exception) {
                null
            }
        }

        @JvmStatic
        fun listCachedFiles(): String {
            val map = cachedFiles()
            val array = JSONArray()
            val keys = map.keys()
            while (keys.hasNext()) {
                val uri = keys.next()
                val path = map.optString(uri, "")
                val file = File(path)
                if (path.isEmpty() || !file.isFile) continue
                val entry = JSONObject()
                entry.put("uri", uri)
                entry.put("cached_path", path)
                entry.put("file_name", file.name)
                entry.put("file_size", file.length())
                array.put(entry)
            }
            return array.toString()
        }

        @JvmStatic
        fun removeCachedPath(uri: String) {
            val map = cachedFiles()
            val path = map.optString(uri, "")
            if (path.isNotEmpty()) {
                try {
                    File(path).delete()
                } catch (_: Exception) {
                    // Best effort; the map entry is removed either way.
                }
            }
            map.remove(uri)
            prefs()?.edit()?.putString(KEY_CACHED_FILES, map.toString())?.apply()
        }

        @JvmStatic
        fun getAndClearShareCount(): Int = shareCount.getAndSet(0)

        @JvmStatic
        fun getAndClearPendingTransferAction(): String = pendingTransferAction.getAndSet("")

        // ------------------------------------------------------------------
        // Downloads / external opening / media
        // ------------------------------------------------------------------

        @JvmStatic
        fun saveFileToPublicDownloads(cachePath: String, fileName: String, mimeType: String): Boolean {
            val ctx = context() ?: return false
            val source = File(cachePath)
            if (!source.isFile) return false
            return try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, mimeType)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val resolver = ctx.contentResolver
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: return false
                    val output = resolver.openOutputStream(uri) ?: return false
                    output.use { out -> source.inputStream().use { it.copyTo(out) } }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    true
                } else {
                    @Suppress("DEPRECATION")
                    val downloads = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS,
                    )
                    downloads.mkdirs()
                    source.copyTo(File(downloads, fileName), overwrite = true)
                    true
                }
            } catch (_: Exception) {
                false
            }
        }

        @JvmStatic
        fun openFileExternally(path: String, mimeType: String): Boolean {
            val ctx = context() ?: return false
            val file = File(path)
            if (!file.isFile) return false
            return try {
                val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mimeType)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JvmStatic
        fun openMediaStream(
            streamUrl: String,
            title: String,
            mimeType: String,
            mediaId: String,
            preferencesJson: String,
        ): Boolean {
            // MVP: hand the localhost stream to an external player.
            // TODO(Rio Drive): native player with PiP, media session,
            // subtitle/speed preferences and playback-history recording.
            val ctx = context() ?: return false
            return try {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.parse(streamUrl), mimeType)
                    putExtra("title", title)
                    putExtra("media_id", mediaId)
                    putExtra("preferences", preferencesJson)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JvmStatic
        fun getPlaybackHistory(): String {
            // TODO(Rio Drive): persist history from the native player.
            return "[]"
        }

        // ------------------------------------------------------------------
        // Diagnostics / storage
        // ------------------------------------------------------------------

        @JvmStatic
        fun getSystemDiagnosticsJson(): String {
            val ctx = context()
            val json = JSONObject()
            json.put("manufacturer", Build.MANUFACTURER ?: "")
            json.put("model", Build.MODEL ?: "")
            json.put("androidSdk", Build.VERSION.SDK_INT)
            json.put("androidRelease", Build.VERSION.RELEASE ?: "")
            json.put("packageName", ctx?.packageName ?: "")
            json.put("networkAvailable", isNetworkAvailable())
            json.put("deviceAuthenticationAvailable", isDeviceAuthenticationAvailable())
            val freeBytes = try {
                StatFs(ctx?.filesDir?.absolutePath ?: "/data").availableBytes
            } catch (_: Exception) {
                0L
            }
            json.put("freeBytes", freeBytes)
            return json.toString()
        }

        @JvmStatic
        fun getDeviceDownloadsJson(): String {
            val ctx = context()
            var bytes = 0L
            var count = 0
            var measured = false
            if (ctx != null && Build.VERSION.SDK_INT >= 29) {
                try {
                    ctx.contentResolver.query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        arrayOf(MediaStore.Downloads.SIZE),
                        null,
                        null,
                        null,
                    )?.use { cursor ->
                        val sizeIndex = cursor.getColumnIndex(MediaStore.Downloads.SIZE)
                        while (cursor.moveToNext()) {
                            count++
                            if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                                bytes += cursor.getLong(sizeIndex)
                            }
                        }
                        measured = true
                    }
                } catch (_: Exception) {
                    measured = false
                }
            }
            val json = JSONObject()
            json.put("bytes", bytes)
            json.put("fileCount", count)
            json.put("measured", measured)
            return json.toString()
        }
    }
}
