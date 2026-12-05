package ir.barbarg.auto

import android.Manifest
import android.app.Activity
import android.net.Uri
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.activity.result.contract.ActivityResultContracts
import java.security.MessageDigest
import android.content.Context
import android.content.ComponentName
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.WebResourceRequest
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Spinner
import android.widget.ArrayAdapter
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.lifecycle.lifecycleScope
import ir.barbarg.auto.data.LocalDatabase
import ir.barbarg.auto.data.SupabaseSession
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class MainActivity : AppCompatActivity() {
    private lateinit var localDb: LocalDatabase
    private lateinit var supabaseSession: SupabaseSession
    private var dashboard: WebView? = null
    private var contentRoot: FrameLayout? = null
    private var lastTraceCode = ""
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val uris: Array<Uri>? = if (result.resultCode == Activity.RESULT_OK && data != null) {
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, data)
        } else null
        fileCallback?.onReceiveValue(uris)
        fileCallback = null
    }
    private val baseInfoPrefs by lazy { getSharedPreferences("barbarg_base_info_cache", MODE_PRIVATE) }
    private val credentialPrefs by lazy { getSharedPreferences("barbarg_driver_credentials", MODE_PRIVATE) }
    private val automationPrefs by lazy { getSharedPreferences("barbarg_automation", MODE_PRIVATE) }

    private fun credentialKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "barname_driver_password_key"
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    private fun saveDriverPassword(password: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, credentialKey())
        val encrypted = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        credentialPrefs.edit()
            .putString("password_iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("password_data", Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply()
    }

    private fun readDriverPassword(): String {
        val iv = credentialPrefs.getString("password_iv", null) ?: return ""
        val data = credentialPrefs.getString("password_data", null) ?: return ""
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, credentialKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) { "" }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        localDb = LocalDatabase(this)
        supabaseSession = SupabaseSession(this)
        lastTraceCode = localDb.latestIssuedTrace()
        // داشبورد بدون ورود داخلی اجرا می‌شود؛ ورود رسمی از صفحه سامانه انجام می‌شود.
        openDashboard()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                finish()
            }
        })
    }

    private fun isAutomationServiceEnabled(): Boolean {
        val component = ComponentName(this, ir.barbarg.auto.automation.BarbargAutomationService::class.java)
            .flattenToString()
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.split(':').any { it.equals(component, ignoreCase = true) }
    }

    private fun openAutomationSettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) {
            notifyPage(false, "بازکردن تنظیمات دسترسی‌پذیری ناموفق بود: " + (e.message ?: "خطای نامشخص"))
        }
    }

    private fun beginAutomation(payload: String, driverNationalCode: String) {
        val bol = try { JSONObject(payload) } catch (_: Exception) { null }
        if (bol == null) {
            notifyPage(false, "ساختار اطلاعات حمل خوانده نشد؛ صدور آغاز نشد.")
            return
        }
        val problems = validateBolNative(bol)
        if (problems.isNotEmpty()) {
            notifyPage(false, "پیش از صدور، این موارد باید اصلاح شوند: " + problems.joinToString("، "))
            return
        }
        // Duplicate protection: the same shipment details must not start a second issuance.
        val fingerprint = fingerprintOf(bol)
        val existing = localDb.activeAttempt(fingerprint)
        if (existing != null) {
            notifyPage(false, duplicateMessage(existing))
            return
        }
        if (!localDb.startAttempt(fingerprint, driverNationalCode, summaryOf(bol))) {
            notifyPage(false, "ثبت سابقه این تلاش در پایگاه داده ناموفق بود؛ برای جلوگیری از صدور تکراری، کار شروع نشد.")
            return
        }
        automationPrefs.edit()
            .putString("payload", payload)
            .putString("current_fingerprint", fingerprint)
            .putBoolean("automation_requested", true)
            .putBoolean("pending_launch", true)
            .putBoolean("observe_trace", false)
            .putString("suggested_trace", "")
            .putInt("menu_attempts", 0)
            .putLong("menu_last_try", 0L)
            .putBoolean("welcome_login_clicked", false)
            .putBoolean("login_clicked", false)
            .putBoolean("target_clicked", false)
            .putBoolean("vehicle_selected", false)
            .putBoolean("driver_selected", false)
            .putBoolean("new_cargo_clicked", false)
            .putInt("workflow_step", 1)
            .putString("stage", "waiting_accessibility")
            .putString("status", "اطلاعات حمل ذخیره شد؛ در حال آماده‌سازی اتوماسیون اپ رسمی.")
            .putString("driver_national_code", driverNationalCode)
            .apply()

        if (isAutomationServiceEnabled()) {
            automationPrefs.edit().putBoolean("pending_launch", false).apply()
            launchOfficialMobileApp(driverNationalCode)
        } else {
            notifyPage(false, "برای تکمیل خودکار، سرویس «تکمیل خودکار باربرگ» را در صفحه تنظیمات دسترسی‌پذیری فعال کنید؛ پس از بازگشت، اپ رسمی باز می‌شود.")
            openAutomationSettings()
        }
    }

    private fun duplicateMessage(existing: JSONObject): String {
        val trace = existing.optString("traceCode")
        return if (existing.optString("status") == "ISSUED") {
            "این باربرگ قبلاً با کد رهگیری " + trace + " ثبت شده است؛ صدور تکراری انجام نمی‌شود. " +
                "اگر حمل جدیدی است، مشخصات آن (مثلاً ساعت حمل) باید متفاوت باشد."
        } else {
            "برای همین اطلاعات، یک صدور نیمه‌کاره وجود دارد (وضعیت: " + existing.optString("status") + "). " +
                "اگر در اپ رسمی ثبت شد، کد رهگیری را در برنامه ثبت کنید؛ اگر ثبت نشد، همان تلاش را از سوابق لغو کنید."
        }
    }

    private fun summaryOf(bol: JSONObject): String =
        listOf(bol.optString("DriverName"), bol.optString("GoodName"),
            bol.optString("LoadingPlaceAddress") + " ← " + bol.optString("OffLoadingPlaceAddress"),
            bol.optString("TransportDate", bol.optString("IssueDate")))
            .filter { it.isNotBlank() }.joinToString(" | ").take(300)

    private fun toLatinDigits(value: String): String = buildString {
        for (ch in value) append(
            when (ch) {
                in '\u06F0'..'\u06F9' -> ('0' + (ch - '\u06F0'))
                in '\u0660'..'\u0669' -> ('0' + (ch - '\u0660'))
                else -> ch
            }
        )
    }

    private fun isValidNationalCodeNative(raw: String): Boolean {
        val c = toLatinDigits(raw).filter { it.isDigit() }
        if (c.length != 10 || c.all { it == c[0] }) return false
        val sum = (0 until 9).sumOf { (c[it] - '0') * (10 - it) }
        val r = sum % 11
        val check = c[9] - '0'
        return if (r < 2) check == r else check == 11 - r
    }

    private fun normalizeMobileNative(raw: String): String {
        var m = toLatinDigits(raw).filter { it.isDigit() }
        if (m.startsWith("0098") && m.length == 14) m = "0" + m.substring(4)
        else if (m.startsWith("98") && m.length == 12) m = "0" + m.substring(2)
        else if (m.length == 10 && m.startsWith("9")) m = "0$m"
        return m
    }

    /** Defence in depth: the dashboard validates too, but nothing reaches the official app unchecked. */
    private fun validateBolNative(bol: JSONObject): List<String> {
        val problems = ArrayList<String>()
        if (!isValidNationalCodeNative(bol.optString("DriverNationalCode"))) problems.add("کد ملی راننده نامعتبر است")
        if (!Regex("09\\d{9}").matches(normalizeMobileNative(bol.optString("SenderMobile")))) problems.add("همراه فرستنده نامعتبر است")
        if (!Regex("09\\d{9}").matches(normalizeMobileNative(bol.optString("RecieverMobile")))) problems.add("همراه گیرنده نامعتبر است")
        val weight = bol.optJSONObject("Goods")?.optJSONArray("BOLGoodCnt")?.optJSONObject(0)
            ?.optString("WeightKg").orEmpty()
        if ((toLatinDigits(weight).replace(",", "").toDoubleOrNull() ?: 0.0) <= 0.0) problems.add("وزن کالا نامعتبر است")
        if (bol.optString("LoadingPlaceAddress").isBlank()) problems.add("مبدأ خالی است")
        if (bol.optString("OffLoadingPlaceAddress").isBlank()) problems.add("مقصد خالی است")
        return problems
    }

    private fun fingerprintOf(bol: JSONObject): String {
        val goods = bol.optJSONObject("Goods")?.optJSONArray("BOLGoodCnt")?.optJSONObject(0)
        val parts = listOf(
            toLatinDigits(bol.optString("DriverNationalCode")).filter { it.isDigit() },
            normalizeMobileNative(bol.optString("SenderMobile")),
            normalizeMobileNative(bol.optString("RecieverMobile")),
            bol.optString("LoadingPlaceAddress"),
            bol.optString("OffLoadingPlaceAddress"),
            bol.optString("GoodName"),
            goods?.optString("WeightKg").orEmpty(),
            bol.optString("TransportDate", bol.optString("IssueDate")),
            bol.optString("TransportTime"),
            bol.optString("Freightage")
        ).map { toLatinDigits(it).replace(Regex("\\s+"), " ").trim().lowercase() }
        val digest = MessageDigest.getInstance("SHA-256").digest(parts.joinToString("|").toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    override fun onResume() {
        super.onResume()
        if (automationPrefs.getBoolean("pending_launch", false) && isAutomationServiceEnabled()) {
            automationPrefs.edit().putBoolean("pending_launch", false).apply()
            launchOfficialMobileApp(automationPrefs.getString("driver_national_code", "") ?: "")
        }
    }

    private fun launchOfficialMobileApp(driverNationalCode: String = "") {
        // Package name supplied from the installed official app details.
        val packageName = "com.baarnameshahri"
        val launcherIntent = packageManager.getLaunchIntentForPackage(packageName)

        // Resolve the exported launcher activity dynamically. Do not guess Activity class names.
        val resolvedIntent = launcherIntent ?: run {
            val query = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(packageName)
            packageManager.queryIntentActivities(query, 0)
                .firstOrNull()
                ?.activityInfo
                ?.let { info ->
                    Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClassName(info.packageName, info.name)
                }
        }

        if (resolvedIntent == null) {
            val installed = try {
                packageManager.getApplicationInfo(packageName, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }

            val message = if (installed) {
                "برنامه رسمی با شناسه com.baarnameshahri نصب است، اما اندروید هیچ فعالیتی با نقش لانچر برای آن پیدا نکرد. نسخه برنامه یا فعال‌بودن آن بررسی شود."
            } else {
                "برنامه رسمی باربرگ با شناسه com.baarnameshahri در همین فضای کاربری اندروید پیدا نشد. نصب‌بودن آن در همین پروفایل بررسی شود."
            }
            notifyPage(false, message)
            return
        }

        try {
            resolvedIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(resolvedIntent)

            val suffix = if (automationPrefs.getBoolean("automation_requested", false)) {
                " پس از ورود راننده، اتوماسیون انتخاب بارنامه حقیقی شهری و تکمیل فرم‌ها را آغاز می‌کند."
            } else if (driverNationalCode.matches(Regex("\\d{10}"))) {
                " کد ملی راننده برای اجرای فرایند آماده شد."
            } else {
                " ورود و ثبت باربرگ را در اپ رسمی انجام دهید."
            }
            notifyPage(true, "اپلیکیشن رسمی باربرگ اجرا شد." + suffix)
        } catch (e: Exception) {
            notifyPage(false, "اجرای اپلیکیشن رسمی باربرگ ناموفق بود: " + (e.message ?: "خطای نامشخص"))
        }
    }
    private fun openDashboard() {
        val root = FrameLayout(this)
        val web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = false
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            addJavascriptInterface(UtcmsBridge(), "BarbargNative")
            webChromeClient = object : WebChromeClient() {
                // Needed for the Excel/CSV import (<input type="file"> does nothing without it).
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: WebChromeClient.FileChooserParams?
                ): Boolean {
                    if (filePathCallback == null || fileChooserParams == null) return false
                    fileCallback?.onReceiveValue(null)
                    fileCallback = filePathCallback
                    return try {
                        fileChooser.launch(fileChooserParams.createIntent())
                        true
                    } catch (_: Exception) {
                        fileCallback = null
                        filePathCallback.onReceiveValue(null)
                        false
                    }
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                    // The bridged dashboard must never navigate to a remote origin.
                    return !url.startsWith("file:///android_asset/")
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    return !request.url.toString().startsWith("file:///android_asset/")
                }

                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    if (url.startsWith("file:///android_asset/")) {
                        view.addJavascriptInterface(UtcmsBridge(), "BarbargNative")
                        UtcmsBridge().loadRequiredBaseInfo()
                    }
                }
            }
        }
        dashboard = web
        contentRoot = root
        root.addView(
            web,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)
        web.loadUrl("file:///android_asset/index.html")
    }

    inner class UtcmsBridge {
        @JavascriptInterface
        fun openOfficialBarbarg() {
            runOnUiThread { launchOfficialMobileApp() }
        }

        @JavascriptInterface
        fun enableAutomation() {
            runOnUiThread { openAutomationSettings() }
        }

        @JavascriptInterface
        fun getAutomationStatus(): String {
            val result = JSONObject()
                .put("enabled", isAutomationServiceEnabled())
                .put("requested", automationPrefs.getBoolean("automation_requested", false))
                .put("stage", automationPrefs.getString("stage", "idle"))
                .put("message", automationPrefs.getString("status", "سرویس تکمیل خودکار هنوز اجرا نشده است."))
                .put("screen", automationPrefs.getString("last_screen", ""))
            return result.toString()
        }

        @JavascriptInterface
        fun hasSavedDriverPassword(): Boolean = readDriverPassword().isNotBlank()

        @JavascriptInterface
        fun saveDriverCredentials(nationalCode: String, password: String): Boolean {
            if (!nationalCode.matches(Regex("\\d{10}"))) return false
            return try {
                if (password.isNotBlank()) {
                    saveDriverPassword(password)
                } else if (readDriverPassword().isBlank()) {
                    return false
                }
                credentialPrefs.edit().putString("driver_national_code", nationalCode).apply()
                true
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun copyDriverCredential(kind: String): Boolean {
            val value = when (kind) {
                "nationalCode" -> credentialPrefs.getString("driver_national_code", "") ?: ""
                "password" -> readDriverPassword()
                else -> ""
            }
            if (value.isBlank()) return false
            return try {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("اطلاعات ورود راننده", value))
                true
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun saveLocalRecord(type: String, key: String, json: String): Boolean {
            return try {
                val record = JSONObject(json)
                val saved = localDb.put(type, key, record)
                // Cloud sync is independent from UTCMS driver authentication.
                saved
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun listLocalRecords(type: String): String =
            try { localDb.all(type).toString() } catch (_: Exception) { "[]" }

        @JavascriptInterface
        fun deleteLocalRecord(type: String, key: String): Boolean =
            try { localDb.delete(type, key) } catch (_: Exception) { false }

        @JavascriptInterface
        fun connectService(nationalCode: String, mobile: String) {
            runOnUiThread {
                if (!nationalCode.matches(Regex("\\d{10}"))) {
                    notifyPage(false, "کد ملی راننده برای شروع نشست خودکار معتبر نیست.")
                    return@runOnUiThread
                }
                if (!isAutomationServiceEnabled()) {
                    notifyPage(false, "سرویس تکمیل خودکار در تنظیمات اندروید فعال نیست.")
                    openAutomationSettings()
                    return@runOnUiThread
                }
                // Start the automation session before opening the official app.
                // Previously this method only launched the app, leaving automation_requested=false.
                automationPrefs.edit()
                    .putString("payload", "{}")
                    .putString("driver_national_code", nationalCode)
                    .putBoolean("automation_requested", true)
                    .putBoolean("pending_launch", false)
                    .putBoolean("welcome_login_clicked", false)
                    .putBoolean("login_clicked", false)
                    .putBoolean("target_clicked", false)
                    .putInt("workflow_step", 1)
                    .putInt("menu_attempts", 0)
                    .putLong("menu_last_try", 0L)
                    .putBoolean("observe_trace", false)
                    .putString("current_fingerprint", "")
                    .putString("stage", "starting_login_session")
                    .putString("status", "نشست خودکار فعال شد؛ در انتظار صفحه ورود اپ رسمی.")
                    .apply()
                launchOfficialMobileApp(nationalCode)
            }
        }

        @JavascriptInterface
        fun getAttempts(): String =
            try { localDb.listAttempts().toString() } catch (_: Exception) { "[]" }

        @JavascriptInterface
        fun getCurrentFingerprint(): String = automationPrefs.getString("current_fingerprint", "").orEmpty()

        @JavascriptInterface
        fun getSuggestedTrace(): String = automationPrefs.getString("suggested_trace", "").orEmpty()

        @JavascriptInterface
        fun getDiagnostics(): String = automationPrefs.getString("diagnostics", "").orEmpty()

        /** The only way an attempt becomes ISSUED: a tracking code that the user typed or confirmed. */
        @JavascriptInterface
        fun recordTraceCode(fingerprint: String, rawCode: String, source: String): Boolean {
            val code = toLatinDigits(rawCode).filter { it.isDigit() }
            if (code.length !in 6..20) return false
            val safeSource = if (source == "suggested_confirmed") source else "manual"
            return try {
                val attempt = localDb.attemptFor(fingerprint) ?: return false
                if (attempt.optString("status") == "ISSUED") return false
                val saved = localDb.recordTrace(fingerprint, code, safeSource)
                if (saved) {
                    automationPrefs.edit().putBoolean("observe_trace", false).putString("suggested_trace", "").apply()
                    lastTraceCode = code
                }
                saved
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun cancelAttempt(fingerprint: String): Boolean =
            try {
                val ok = localDb.setAttemptStatus(fingerprint, "CANCELLED")
                if (ok && automationPrefs.getString("current_fingerprint", "") == fingerprint) {
                    automationPrefs.edit().putBoolean("automation_requested", false)
                        .putBoolean("observe_trace", false).apply()
                }
                ok
            } catch (_: Exception) { false }

        @JavascriptInterface
        fun getBolHistory(): String =
            try { localDb.bolHistory().toString() } catch (_: Exception) { "[]" }

        @JavascriptInterface
        fun loadBaseInfo(kind: String) {
            val allowed = setOf("goodTypes", "loadingTypes", "packingTypes", "goods", "provinceCities")
            if (kind !in allowed) {
                notifyBaseInfo(kind, false, "نوع فهرست در برنامه پشتیبانی نمی‌شود.")
                return
            }
            val cached = baseInfoPrefs.getString(kind, null)
            val cachedAt = baseInfoPrefs.getLong(kind + "_at", 0L)
            if (!cached.isNullOrBlank() && System.currentTimeMillis() - cachedAt < 24L * 60L * 60L * 1000L) {
                notifyBaseInfo(kind, true, cached)
                return
            }
            lifecycleScope.launch {
                try {
                    val data = supabaseSession.loadBaseInfo(kind)
                    baseInfoPrefs.edit().putString(kind, data)
                        .putLong(kind + "_at", System.currentTimeMillis()).apply()
                    notifyBaseInfo(kind, true, data)
                } catch (e: Exception) {
                    if (!cached.isNullOrBlank()) notifyBaseInfo(kind, true, cached)
                    else notifyBaseInfo(kind, false, e.message ?: "دریافت فهرست از UTCMS ناموفق بود.")
                }
            }
        }

        fun loadRequiredBaseInfo() {
            listOf("goodTypes", "loadingTypes", "packingTypes", "goods", "provinceCities")
                .forEach { loadBaseInfo(it) }
        }

        @JavascriptInterface
        fun issueBol(json: String) {
            runOnUiThread {
                val nationalCode = try { JSONObject(json).optString("DriverNationalCode") } catch (_: Exception) { "" }
                if (!nationalCode.matches(Regex("\\d{10}"))) {
                    notifyPage(false, "کد ملی معتبر راننده در اطلاعات انتخاب‌شده پیدا نشد؛ ابتدا راننده را انتخاب و اطلاعاتش را ذخیره کنید.")
                } else {
                    beginAutomation(json, nationalCode)
                }
            }
        }

        @JavascriptInterface
        fun startTransport() = runGpsOperation("شروع حمل")

        @JavascriptInterface
        fun sendTrack() = runGpsOperation("ثبت موقعیت")

        @JavascriptInterface
        fun endTransport(receiptNo: Int, receiptTime: Int) = runGpsOperation("پایان حمل")
    }

    private fun syncLocalRecord(type: String, key: String, record: JSONObject) {
        val entity = when (type) {
            "vehicle" -> "vehicles"
            "driver" -> "drivers"
            "cargo" -> "cargo"
            "route" -> "routes"
            else -> return
        }
        val mapped = cloudRecord(type, key, record) ?: return
        lifecycleScope.launch { supabaseSession.sync(entity, "upsert", mapped) }
    }

    private fun syncExistingLocalData() {
        lifecycleScope.launch {
            val mapping = listOf("vehicle" to "vehicles", "driver" to "drivers", "cargo" to "cargo", "route" to "routes")
            mapping.forEach { (type, entity) ->
                // Push local changes first, then restore cloud-only records to this device.
                val rows = localDb.all(type)
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val key = row.optString("key")
                    val data = row.optJSONObject("data") ?: continue
                    val mapped = cloudRecord(type, key, data)
                    if (mapped != null) supabaseSession.sync(entity, "upsert", mapped)
                }
                val remote = supabaseSession.list(entity) ?: return@forEach
                for (i in 0 until remote.length()) {
                    val row = remote.optJSONObject(i) ?: continue
                    val key = row.optString("local_key")
                    val metadata = row.optJSONObject("metadata") ?: continue
                    if (key.isNotBlank() && localDb.get(type, key) == null) localDb.put(type, key, metadata)
                }
            }
        }
    }

    private fun cloudRecord(type: String, key: String, record: JSONObject): JSONObject? {
        val mapped = JSONObject()
        when (type) {
            "vehicle" -> {
                mapped.put("local_key", key).put("plate_id", key)
                listOf("plate_type", "vehicle_type", "capacity").forEach { if (record.has(it)) mapped.put(it, record.get(it)) }
            }
            "driver" -> {
                mapped.put("local_key", key).put("national_code", key)
                listOf("mobile", "full_name").forEach { if (record.has(it)) mapped.put(it, record.get(it)) }
            }
            "cargo" -> {
                mapped.put("local_key", key)
                mapped.put("title", record.optString("c_name", record.optString("title", key)))
                if (record.has("goods_code")) mapped.put("goods_code", record.get("goods_code"))
            }
            "route" -> {
                mapped.put("local_key", key)
                if (record.has("origin")) mapped.put("origin", record.get("origin"))
                if (record.has("destination")) mapped.put("destination", record.get("destination"))
            }
            else -> return null
        }
        mapped.put("metadata", record)
        return mapped
    }

    private fun syncBolIssuance(trace: String, request: JSONObject, response: JSONObject, status: String) {
        val payload = JSONObject()
            .put("local_trace_code", trace.ifBlank { "LOCAL-" + System.currentTimeMillis() })
            .put("status", status)
            .put("request_payload", request)
            .put("response_payload", response)
        if (trace.isNotBlank()) payload.put("trace_code", trace)
        lifecycleScope.launch { supabaseSession.sync("bol", "upsert", payload) }
    }

    private fun runGpsOperation(label: String) {
        notifyPage(false, "$label تا زمان اتصال نشست رسمی راننده به سرویس صدور غیرفعال است.")
    }

    private fun currentGps(): Location? {
        val fine = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 501)
            return null
        }
        val manager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val candidates = manager.getProviders(true).mapNotNull { provider ->
            try { manager.getLastKnownLocation(provider) } catch (_: SecurityException) { null }
        }
        val best = candidates.maxByOrNull { it.time } ?: return null
        if (System.currentTimeMillis() - best.time > 120_000L) return null
        return best
    }

    private fun gpsJson(location: Location) = JSONObject()
        .put("Latitude", location.latitude)
        .put("Longitude", location.longitude)
        .put("Altitude", location.altitude)
        .put("Bearing", location.bearing.toDouble())
        .put("NumberOfSatellite", 0)
        .put("PDOP", 0)
        .put("GPSSpeed", (location.speed * 3.6f).toInt())
        .put("GPSMaxSpeed", 0)
        .put("GPSTotalTraveledDistance", 0)

    private fun notifyBaseInfo(kind: String, success: Boolean, data: String) {
        val payload = JSONObject().put("kind", kind).put("success", success).put("data", data)
        dashboard?.post {
            dashboard?.evaluateJavascript(
                "window.onBaseInfo && window.onBaseInfo(" + JSONObject.quote(payload.toString()) + ")",
                null
            )
        }
    }

    private fun notifyPage(success: Boolean, message: String, trace: String = "") {
        val payload = JSONObject().put("success", success).put("message", message).put("traceCode", trace)
        dashboard?.post {
            dashboard?.evaluateJavascript(
                "window.onNativeResult && window.onNativeResult(" + JSONObject.quote(payload.toString()) + ")",
                null
            )
        }
    }

    override fun onDestroy() {
        if (::localDb.isInitialized) localDb.close()
        dashboard?.stopLoading()
        dashboard?.removeJavascriptInterface("BarbargNative")
        dashboard?.destroy()
        contentRoot = null
        super.onDestroy()
    }
}
