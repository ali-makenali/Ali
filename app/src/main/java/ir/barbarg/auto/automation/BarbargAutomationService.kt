package ir.barbarg.auto.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.graphics.Path
import android.accessibilityservice.GestureDescription
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/**
 * UI automation for the user's installed official Barname app.
 * It only acts inside com.baarnameshahri and deliberately stops at final issuance confirmation.
 */
class BarbargAutomationService : AccessibilityService() {

    companion object {
        private const val TARGET_PACKAGE = "com.baarnameshahri"
        private const val PREFS = "barbarg_automation"
        private const val MAX_MENU_ATTEMPTS = 8
        private const val MENU_RETRY_DELAY_MS = 2500L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastScheduledAt = 0L
    private var lastStatus = ""
    private val clickedActions = mutableSetOf<String>()
    private val automationWatchdog = object : Runnable {
        override fun run() {
            if (!prefs.getBoolean("automation_requested", false) && !isObservingTrace()) return
            processCurrentScreen()
            handler.postDelayed(this, 900L)
        }
    }

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    private fun startAutomationWatchdog() {
        handler.removeCallbacks(automationWatchdog)
        if (prefs.getBoolean("automation_requested", false) || isObservingTrace()) {
            handler.postDelayed(automationWatchdog, 500L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = serviceInfo.apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = 350
            flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        prefs.edit().putBoolean("service_connected", true)
            .putString("service_status", "سرویس تکمیل خودکار فعال است.").apply()
        // Resume an already requested session even if Android does not emit a fresh
        // content-change event when the official app returns to the foreground.
        startAutomationWatchdog()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        prefs.edit().putBoolean("service_connected", false).apply()
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        prefs.edit().putString("service_status", "سرویس تکمیل خودکار موقتاً متوقف شد.").apply()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.packageName?.toString() != TARGET_PACKAGE) return
        if (!prefs.getBoolean("automation_requested", false) && !isObservingTrace()) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastScheduledAt < 450L) return
        lastScheduledAt = now
        startAutomationWatchdog()
        handler.postDelayed({ processCurrentScreen() }, 250L)
    }

    /** After the form is filled the service only READS the screen, looking for a tracking code. */
    private fun isObservingTrace(): Boolean =
        prefs.getBoolean("observe_trace", false) &&
            System.currentTimeMillis() < prefs.getLong("observe_until", 0L)

    private fun observeTraceCode() {
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != TARGET_PACKAGE) return
        val nodes = ArrayList<AccessibilityNodeInfo>()
        collectNodes(root, nodes, 0)
        val screen = normalize(nodes.mapNotNull { nodeText(it).takeIf(String::isNotBlank) }.joinToString(" | "))
        val match = Regex("کد\\s*رهگیری[^0-9]{0,25}([0-9]{6,20})").find(screen) ?: return
        val code = match.groupValues[1]
        if (prefs.getString("suggested_trace", "") == code) return
        // A suggestion only: the user must confirm it inside this app before it counts as issued.
        prefs.edit().putString("suggested_trace", code)
            .putLong("suggested_trace_at", System.currentTimeMillis()).apply()
        setStatus("روی صفحه اپ رسمی عددی کنار «کد رهگیری» دیده شد (" + code +
            "). این فقط پیشنهاد است؛ در برنامه خودمان با مقایسه با اپ رسمی تأییدش کنید.",
            "trace_suggested", "")
    }

    private fun processCurrentScreen() {
        if (!prefs.getBoolean("automation_requested", false)) {
            if (isObservingTrace()) observeTraceCode()
            return
        }
        val root = rootInActiveWindow ?: run {
            setStatus("صفحه اپ رسمی هنوز آماده خواندن نیست؛ منتظر صفحه بعدی هستم.", "waiting_screen", "")
            return
        }
        if (root.packageName?.toString() != TARGET_PACKAGE) return

        val nodes = ArrayList<AccessibilityNodeInfo>()
        collectNodes(root, nodes, 0)
        val texts = nodes.mapNotNull { nodeText(it).takeIf(String::isNotBlank) }
        val screen = texts.joinToString(" | ").take(1800)
        val normalizedScreen = normalize(screen)
        val payload = try {
            JSONObject(prefs.getString("payload", "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }

        if (isFinalReview(normalizedScreen)) {
            prefs.edit().putBoolean("automation_requested", false)
                .putBoolean("observe_trace", true)
                .putLong("observe_until", System.currentTimeMillis() + 30L * 60L * 1000L)
                .putString("suggested_trace", "")
                .putString("stage", "awaiting_manual_confirmation").apply()
            markAttempt("AWAITING_FINAL_CONFIRM")
            setStatus(
                "اطلاعات واردشده آماده بازبینی است. برای جلوگیری از ثبت ناخواسته، تأیید و صدور نهایی را خودتان در اپ رسمی انجام دهید.",
                "awaiting_manual_confirmation",
                screen
            )
            return
        }

        // First page of the official app: the standalone "ورود" button appears
        // before the national-code/password form. Handle this screen separately.
        val hasCredentialForm = containsPhrase(normalizedScreen, "رمز عبور") ||
            containsPhrase(normalizedScreen, "کلمه عبور") ||
            nodes.any { it.isVisibleToUser && it.isEditable }
        val hasStandaloneLoginAction = nodes.any { node ->
            node.isVisibleToUser &&
                normalize(nodeText(node)).trim() in listOf("ورود", "ورود به سامانه", "ورود کاربران")
        }
        if (!hasCredentialForm && hasStandaloneLoginAction &&
            !prefs.getBoolean("welcome_login_clicked", false)) {
            if (clickLoginAction(nodes)) {
                prefs.edit().putBoolean("welcome_login_clicked", true)
                    .putString("stage", "opening_login_form").apply()
                setStatus("دکمه ورود صفحه اول انتخاب شد؛ منتظر بازشدن فرم کد ملی و رمز هستم.",
                    "opening_login_form", screen)
            } else {
                setStatus("دکمه ورود در صفحه اول دیده شد اما کلیک روی خود دکمه یا والد آن موفق نشد.",
                    "welcome_login_not_clicked", screen)
            }
            return
        }

        if (isLoginScreen(normalizedScreen)) {
            // The captcha is a human check of the official system: it is never read, solved or filled here.
            val loginFill = fillLoginCredentials(nodes)
            if (!loginFill.usernameReady) {
                setStatus("کادر اول کد ملی راننده تکمیل نشد؛ از وارد کردن رمز در کادرهای دیگر جلوگیری شد.",
                    "waiting_national_code", screen)
                return
            }
            if (!loginFill.passwordReady) {
                setStatus("کادر دوم رمز راننده تکمیل نشد؛ کادر کپچا هرگز خودکار پر نمی‌شود.",
                    "waiting_driver_password", screen)
                return
            }
            setStatus("کد ملی و رمز وارد شد. کپچا را خودتان وارد کنید و دکمه «ورود» را بزنید؛ بعد از ورود، ادامه کار خودکار است.",
                "waiting_user_captcha", screen)
            return
        }

        val realUrbanBolLabels = listOf(
            "بارنامه شهری حقیقی",
            "بارنامه حقیقی شهری",
            "بارنامه حقیقی"
        )
        val hasRealUrbanBolOption = realUrbanBolLabels.any { containsPhrase(normalizedScreen, it) }

        // Root cause of the "menu does not open" bug: the target label lives inside the collapsed
        // three-line menu, and nothing ever opened that menu, so the label never became visible.
        if (!prefs.getBoolean("target_clicked", false) && !hasRealUrbanBolOption &&
            prefs.getInt("workflow_step", 1) == 1) {
            if (openNavigationMenu(root, nodes, screen)) return
        }

        if (!prefs.getBoolean("target_clicked", false) && hasRealUrbanBolOption) {
            // The official app has used both word orders in different UI versions.
            // Prefer the exact current label before the shorter fallback phrase.
            if (clickAnyText(nodes, realUrbanBolLabels)) {
                prefs.edit()
                    .putBoolean("target_clicked", true)
                    .putBoolean("plate_dropdown_opened", false)
                    .putBoolean("plate_selected", false)
                    .putBoolean("vehicle_selected", false)
                    .putBoolean("driver_dropdown_opened", false)
                    .putBoolean("driver_selected", false)
                    .putInt("workflow_step", 2)
                    .putString("stage", "sender_information")
                    .apply()
                setStatus("دکمه «بارنامه حقیقی شهری» انتخاب شد؛ در حال بررسی فرم بعدی.", "opening_real_bol", screen)
                return
            }
            setStatus("صفحه اصلی شناسایی شد اما دکمه بارنامه حقیقی شهری در درخت دسترس‌پذیری قابل کلیک نیست.", "target_button_not_clickable", screen)
            return
        }

        val workflowStep = prefs.getInt("workflow_step", 1)

        // Enforce the requested order: sender, receiver, vehicle, driver, cargo, value, origin, destination.
        if (workflowStep == 2 || workflowStep == 3) {
            val expectedParty = if (workflowStep == 2) "فرستنده" else "گیرنده"
            if (containsPhrase(normalizedScreen, expectedParty)) {
                val partyResult = fillPartyContactFields(nodes, payload, workflowStep == 2)
                if (partyResult) {
                    val continueLabels = listOf("ادامه", "ادامه فرایند", "ادامه فرآیند", "مرحله بعد")
                    if (clickAnyText(nodes, continueLabels)) {
                        val following = workflowStep + 1
                        prefs.edit().putInt("workflow_step", following)
                            .putString("stage", if (following == 3) "receiver_information" else "vehicle_selection").apply()
                        setStatus("نام، نام خانوادگی و شماره همراه " + expectedParty +
                            " وارد شد و دکمه ادامه انتخاب شد؛ منتظر صفحه بعد هستم.",
                            "workflow_step_" + following, screen)
                        return
                    }
                    setStatus("سه کادر " + expectedParty + " تکمیل شد، اما دکمه ادامه پیدا نشد؛ مرحله بعد اجرا نمی‌شود.",
                        "party_continue_not_found_" + workflowStep, screen)
                    return
                }
                setStatus("فرم " + expectedParty +
                    " شناسایی شد؛ برای ادامه باید سه کادر نام، نام خانوادگی و شماره همراه با اطلاعات معتبر تکمیل شوند.",
                    "workflow_party_" + workflowStep, screen)
                return
            }
        }

        val driverName = payload.optString("DriverName")
        val driverCode = payload.optString("DriverNationalCode")
        if (workflowStep == 4) {
            if (!prefs.getBoolean("plate_dropdown_opened", false)) {
                if (clickDropdownLabel(nodes, listOf("انتخاب پلاک"))) {
                    prefs.edit().putBoolean("plate_dropdown_opened", true)
                        .putString("stage", "plate_list_opening").apply()
                    setStatus("«انتخاب پلاک» باز شد؛ منتظر نمایش فهرست پلاک‌ها هستم.",
                        "opening_plate_list", screen)
                    return
                }
                setStatus("منتظر گزینه «انتخاب پلاک» هستم؛ تا باز شدن فهرست، پلاکی انتخاب نمی‌شود.",
                    "waiting_plate_dropdown", screen)
                return
            }

            if (!prefs.getBoolean("plate_selected", false)) {
                // Each driver has only one plate, so choose the first actual plate
                // option shown by the official app; do not require a stored plate match.
                val firstVisiblePlate = nodes.firstOrNull { node ->
                    if (!node.isVisibleToUser || !node.isEnabled) return@firstOrNull false
                    val label = normalize(nodeText(node)).trim()
                    if (label.isBlank() || label in listOf(
                            normalize("انتخاب پلاک"), normalize("پلاک"),
                            normalize("ادامه"), normalize("مرحله بعد")
                        )) return@firstOrNull false
                    val digitCount = label.count { it.isDigit() }
                    digitCount >= 5 && node.childCount == 0
                }
                if (firstVisiblePlate != null && performClick(firstVisiblePlate)) {
                    val chosenPlate = nodeText(firstVisiblePlate)
                    prefs.edit().putBoolean("plate_selected", true)
                        .putString("selected_plate", chosenPlate).apply()
                    setStatus("اولین پلاک نمایش‌داده‌شده در فهرست انتخاب شد؛ منتظر دکمه ادامه هستم.",
                        "plate_selected_waiting_continue", screen)
                    return
                }
                setStatus("فهرست «انتخاب پلاک» باز است، اما هنوز گزینه پلاک قابل انتخابی دیده نمی‌شود؛ منتظر بارگذاری فهرست هستم.",
                    "waiting_visible_plate_option", screen)
                return
            }

            if (clickContinue(nodes)) {
                prefs.edit().putBoolean("vehicle_selected", true)
                    .putBoolean("driver_dropdown_opened", false)
                    .putBoolean("driver_selected", false)
                    .putInt("workflow_step", 5)
                    .putString("stage", "driver_selection").apply()
                setStatus("پس از انتخاب پلاک، دکمه «ادامه» زده شد؛ اکنون فهرست راننده باز می‌شود.",
                    "vehicle_continue_clicked", screen)
                return
            }
            setStatus("پلاک انتخاب شده است؛ منتظر دکمه «ادامه» هستم.",
                "plate_waiting_continue", screen)
            return
        }

        if (workflowStep == 5) {
            if (!prefs.getBoolean("driver_dropdown_opened", false)) {
                if (clickDropdownLabel(nodes, listOf("راننده", "انتخاب راننده"))) {
                    prefs.edit().putBoolean("driver_dropdown_opened", true)
                        .putString("stage", "driver_list_opening").apply()
                    setStatus("فهرست کشویی «راننده» باز شد؛ منتظر نمایش نام راننده هستم.",
                        "opening_driver_list", screen)
                    return
                }
                setStatus("منتظر گزینه «راننده» با فلش بازشونده هستم؛ هنوز نامی انتخاب نشده است.",
                    "waiting_driver_dropdown", screen)
                return
            }

            if (!prefs.getBoolean("driver_selected", false)) {
                val matchingDriver = listOf(driverName, driverCode)
                    .filter(String::isNotBlank)
                    .firstOrNull { option -> tryClickValue(nodes, option) }
                if (matchingDriver != null) {
                    prefs.edit().putBoolean("driver_selected", true)
                        .putString("selected_driver", matchingDriver).apply()
                    setStatus("نام راننده از فهرست بازشده انتخاب شد؛ منتظر دکمه «ادامه» هستم.",
                        "driver_selected_waiting_continue", screen)
                    return
                }
                setStatus("فهرست راننده باز شد، اما نام راننده ثبت‌شده در اطلاعات پروژه پیدا نشد؛ راننده دیگری انتخاب نمی‌شود.",
                    "waiting_matching_driver", screen)
                return
            }

            if (clickContinue(nodes)) {
                prefs.edit().putInt("workflow_step", 6)
                    .putString("stage", "cargo_selection").apply()
                setStatus("پس از انتخاب راننده، دکمه «ادامه» زده شد؛ مرحله بعد «ثبت کالای جدید» است.",
                    "driver_continue_clicked", screen)
                return
            }
            setStatus("راننده انتخاب شده است؛ منتظر دکمه «ادامه» هستم.",
                "driver_waiting_continue", screen)
            return
        }

        if (workflowStep == 6 && !prefs.getBoolean("new_cargo_clicked", false) &&
            containsPhrase(normalizedScreen, "ثبت کالای جدید") &&
            prefs.getBoolean("driver_selected", false)) {
            if (clickText(nodes, "ثبت کالای جدید")) {
                prefs.edit().putBoolean("new_cargo_clicked", true).putInt("workflow_step", 60)
                    .putString("stage", "new_cargo").apply()
                setStatus("«ثبت کالای جدید» انتخاب شد؛ در حال تکمیل مشخصات و فهرست کالا.", "new_cargo", screen)
                return
            }
        }

        // If the driver was already selected before automation reached this page, infer that state.
        if (!prefs.getBoolean("driver_selected", false) &&
            driverName.isNotBlank() && containsPhrase(normalizedScreen, driverName) &&
            (containsPhrase(normalizedScreen, "راننده") || containsPhrase(normalizedScreen, "کالا"))) {
            prefs.edit().putBoolean("driver_selected", true).apply()
        }

        val activeStep = prefs.getInt("workflow_step", 1)
        val expectedScreen = when (activeStep) {
            60 -> containsPhrase(normalizedScreen, "کالا") || containsPhrase(normalizedScreen, "ثبت کالای جدید")
            7 -> containsPhrase(normalizedScreen, "ارزش")
            8 -> containsPhrase(normalizedScreen, "مبدا") || containsPhrase(normalizedScreen, "بارگیری")
            9 -> containsPhrase(normalizedScreen, "مقصد") || containsPhrase(normalizedScreen, "تخلیه")
            else -> false
        }
        if (expectedScreen) {
            val optionAction = selectVisibleOptions(nodes, screen, payload)
            if (optionAction.isNotBlank()) {
                setStatus(optionAction, "selecting_lists", screen)
                return
            }

            val fillResult = fillVisibleFields(nodes, screen, payload)
            if (fillResult.changed > 0) {
                setStatus("تعداد " + fillResult.changed + " فیلد از مرحله " + activeStep +
                    " تکمیل شد؛ در حال بررسی ادامه همین مرحله.", "filling_form", screen)
            }

            if (fillResult.recognized > 0 && fillResult.unfilled == 0) {
                val nextLabel = findNextAction(nodes, normalizedScreen)
                if (nextLabel.isNotBlank() && clickText(nodes, nextLabel)) {
                    val following = when (activeStep) { 60 -> 7; 7 -> 8; 8 -> 9; else -> 10 }
                    prefs.edit().putInt("workflow_step", following)
                        .putString("stage", when (following) {
                            7 -> "cargo_value"
                            8 -> "origin_information"
                            9 -> "destination_information"
                            else -> "final_review"
                        }).apply()
                    setStatus("مرحله " + activeStep + " تکمیل شد؛ مرحله بعد طبق ترتیب تعیین‌شده باز می‌شود.",
                        "workflow_step_" + following, screen)
                    return
                }
            }
        }

        if (!expectedScreen && activeStep >= 2) {
            setStatus("منتظر صفحه مرحله " + activeStep + " هستم؛ تا شناسایی بخش درست، مرحله دیگری اجرا نمی‌شود.",
                "waiting_workflow_step_" + activeStep, screen)
        }
    }

    private data class LoginFillResult(val usernameReady: Boolean, val passwordReady: Boolean)

    private fun readSavedDriverPassword(): String {
        return try {
            val credentials = getSharedPreferences("barbarg_driver_credentials", MODE_PRIVATE)
            val iv = credentials.getString("password_iv", null) ?: return ""
            val data = credentials.getString("password_data", null) ?: return ""
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = store.getKey("barname_driver_password_key", null) as? SecretKey ?: return ""
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    private fun fillLoginCredentials(
        nodes: List<AccessibilityNodeInfo>
    ): LoginFillResult {
        val credentials = getSharedPreferences("barbarg_driver_credentials", MODE_PRIVATE)
        val nationalCode = credentials.getString("driver_national_code", "").orEmpty()
        val password = readSavedDriverPassword()

        // Sort editable controls by their actual screen position, not inputType:
        // the official login form order is national code, driver password, captcha.
        val fields = nodes.filter { it.isVisibleToUser && it.isEditable }.sortedWith(
            compareBy<AccessibilityNodeInfo> {
                android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.top
            }.thenBy {
                android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.left
            }
        )
        if (fields.size < 2 || nationalCode.length != 10 || password.isBlank()) {
            return LoginFillResult(false, false)
        }

        val nationalCodeField = fields[0]
        val passwordField = fields[1]

        fun setField(node: AccessibilityNodeInfo, value: String): Boolean {
            if (node.text?.toString()?.trim() == value) return true
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    value
                )
            }
            return try {
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            } catch (_: Exception) {
                false
            }
        }

        // Deliberately never infer username/password roles from inputType:
        // some versions of the official app expose misleading inputType flags.
        val usernameReady = setField(nationalCodeField, nationalCode)
        val passwordReady = setField(passwordField, password)
        return LoginFillResult(usernameReady, passwordReady)
    }

    /**
     * The official sender/receiver forms use six ordered inputs:
     * first name, last name, mobile, then three optional fields set to zero.
     * Fill by visual position because some app versions expose no reliable labels.
     */
    private fun fillPartyContactFields(
        nodes: List<AccessibilityNodeInfo>,
        payload: JSONObject,
        isSender: Boolean
    ): Boolean {
        val values = if (isSender) {
            listOf(
                payload.optString("SenderName").trim(),
                payload.optString("SenderLastName").trim(),
                payload.optString("SenderMobile").trim()
            )
        } else {
            listOf(
                payload.optString("RecieverName").trim(),
                payload.optString("RecieverLastName").trim(),
                payload.optString("RecieverMobile").trim()
            )
        }
        if (values.any { it.isBlank() }) return false

        // WebView versions of the official app do not expose labels and input
        // hints consistently. Accept both editable nodes and EditText controls,
        // discard zero-sized/duplicate wrappers, then use visual top-to-bottom order.
        val candidates = nodes.filter { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@filter false
            val isTextInput = node.isEditable ||
                node.className?.toString()?.contains("EditText", ignoreCase = true) == true
            if (!isTextInput) return@filter false
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            rect.width() > 0 && rect.height() > 0
        }.sortedWith(
            compareBy<AccessibilityNodeInfo> {
                android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.top
            }.thenBy {
                android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.left
            }
        )

        val fields = candidates.distinctBy { node ->
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            "${rect.left}:${rect.top}:${rect.right}:${rect.bottom}"
        }
        if (fields.size < 6) return false

        // The screenshots show six inputs in fixed top-to-bottom order:
        // name, family name, mobile, followed by three optional inputs.
        // Keep the first three sourced from the saved party data and set the
        // remaining three to "0" on both sender and receiver screens.
        val ordered = fields.take(6)
        var allVerified = true
        ordered.forEachIndexed { index, field ->
            val expected = if (index < 3) values[index] else "0"
            val current = field.text?.toString()?.trim().orEmpty()
            if (normalize(current) == normalize(expected)) return@forEachIndexed

            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    expected
                )
            }
            var applied = false
            try {
                field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                applied = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (!applied) {
                    // A second attempt after focusing handles WebView-backed EditTexts
                    // that reject SET_TEXT until they own accessibility focus.
                    field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    applied = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                }
            } catch (_: Exception) {
                applied = false
            }

            val verified = try {
                field.refresh()
                normalize(field.text?.toString()?.trim().orEmpty()) == normalize(expected)
            } catch (_: Exception) {
                false
            }
            if (!verified) allVerified = false
        }
        return allVerified
    }

    private data class FillResult(val changed: Int, val recognized: Int, val unfilled: Int)

    private fun fillVisibleFields(
        nodes: List<AccessibilityNodeInfo>,
        screen: String,
        payload: JSONObject
    ): FillResult {
        var changed = 0
        var recognized = 0
        var unfilled = 0

        nodes.forEachIndexed { index, node ->
            if (!node.isVisibleToUser || !node.isEditable) return@forEachIndexed
            val label = fieldLabel(nodes, index, node)
            val value = valueForLabel(label, screen, payload)
            if (value.isBlank()) return@forEachIndexed

            recognized++
            val current = node.text?.toString()?.trim().orEmpty()
            if (normalize(current) == normalize(value)) return@forEachIndexed

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            val success = try {
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            } catch (_: Exception) {
                false
            }
            if (success) changed++ else unfilled++
        }
        return FillResult(changed, recognized, unfilled)
    }

    private fun fieldLabel(
        nodes: List<AccessibilityNodeInfo>,
        index: Int,
        input: AccessibilityNodeInfo
    ): String {
        val pieces = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            input.hintText?.toString()?.let(pieces::add)
        }
        input.contentDescription?.toString()?.let(pieces::add)
        if (pieces.isEmpty()) {
            for (i in index - 1 downTo maxOf(0, index - 5)) {
                val previous = nodes[i]
                if (previous.isEditable) continue
                val candidate = nodeText(previous)
                if (candidate.isNotBlank() && candidate.length <= 70) {
                    pieces.add(candidate)
                    break
                }
            }
        }
        return normalize(pieces.joinToString(" "))
    }

    private fun valueForLabel(label: String, screen: String, payload: JSONObject): String {
        val s = normalize(screen)
        val l = normalize(label)
        val sender = containsPhrase(s, "فرستنده")
        val receiver = containsPhrase(s, "گیرنده")
        val driver = containsPhrase(s, "راننده")
        val cargo = containsPhrase(s, "کالا") || containsPhrase(s, "ثبت کالای جدید")
        val route = containsPhrase(s, "مبدا") || containsPhrase(s, "مقصد") ||
            containsPhrase(s, "بارگیری") || containsPhrase(s, "تخلیه") || containsPhrase(s, "کرایه")

        if (l.contains("نام خانوادگی") || l.contains("نام‌خانوادگی")) {
            if (sender) return payload.optString("SenderLastName")
            if (receiver) return payload.optString("RecieverLastName")
        }
        if (l.contains("کد ملی") || l.contains("کدملی") || l.contains("شناسه ملی")) {
            if (sender) return payload.optString("SenderNationalID")
            if (receiver) return payload.optString("RecieverNationalID")
            if (driver) return payload.optString("DriverNationalCode")
        }
        if (l.contains("موبایل") || l.contains("همراه") || l.contains("تلفن")) {
            if (sender) return payload.optString("SenderMobile")
            if (receiver) return payload.optString("RecieverMobile")
            if (driver) return payload.optString("DriverMobile")
        }
        if (l.contains("نشانی") || l.contains("آدرس")) {
            if (sender) return payload.optString("SenderAddress")
            if (receiver) return payload.optString("RecieverAddress")
        }

        if (l.contains("نام راننده")) return payload.optString("DriverName")

        if (l.contains("نام کالا") || l == "کالا") return payload.optString("GoodName")
        if (l.contains("نوع کالا") || l.contains("گروه کالا") || l.contains("گروه")) return payload.optString("GoodTypeName")
        if (l.contains("بسته")) return payload.optString("PackingTypeName")
        if (l.contains("وزن")) return goodsValue(payload, "WeightKg")
        if (l.contains("ارزش")) return payload.optString("CargoValue")
        if (l.contains("تعداد") || l.contains("مقدار")) return goodsValue(payload, "Value")
        if (l.contains("توضیحات") || l.contains("شرح کالا")) return goodsValue(payload, "Description")

        if (l.contains("پیش کرایه") || l.contains("پیش‌کرایه")) return payload.optString("PreFreightage")
        if (l.contains("کرایه")) return payload.optString("Freightage")
        if (l.contains("تاریخ")) return payload.optString("TransportDate", payload.optString("IssueDate"))
        if (l.contains("ساعت") || l.contains("زمان")) return payload.optString("TransportTime")
        if (l.contains("مبدا") || l.contains("بارگیری") || l.contains("محل بار")) return payload.optString("LoadingPlaceAddress")
        if (l.contains("مقصد") || l.contains("تخلیه") || l.contains("محل تخلیه")) return payload.optString("OffLoadingPlaceAddress")

        if (l == "نام" || l.contains("نام و نام خانوادگی")) {
            if (sender) return payload.optString("SenderName")
            if (receiver) return payload.optString("RecieverName")
            if (driver) return payload.optString("DriverName")
        }
        if (l.contains("نام فرستنده")) return payload.optString("SenderName")
        if (l.contains("نام گیرنده")) return payload.optString("RecieverName")

        if (route && l.contains("شهر")) {
            if (l.contains("مبدا") || l.contains("بارگیری")) return payload.optString("LoadingCityName")
            if (l.contains("مقصد") || l.contains("تخلیه")) return payload.optString("OffLoadingCityName")
        }
        return ""
    }

    private fun goodsValue(payload: JSONObject, key: String): String {
        val goods = payload.optJSONObject("Goods")?.optJSONArray("BOLGoodCnt")
            ?.optJSONObject(0)
        return goods?.optString(key).orEmpty()
    }

    private fun selectVisibleOptions(
        nodes: List<AccessibilityNodeInfo>,
        screen: String,
        payload: JSONObject
    ): String {
        val normalizedScreen = normalize(screen)
        val choices = listOf(
            payload.optString("GoodName"),
            payload.optString("GoodTypeName"),
            payload.optString("PackingTypeName"),
            payload.optString("LoadingCityName"),
            payload.optString("OffLoadingCityName"),
            payload.optString("SenderTypeName"),
            payload.optString("RecieverTypeName")
        ).filter(String::isNotBlank)

        for (choice in choices) {
            if (tryClickValue(nodes, choice)) {
                return "گزینه «" + choice + "» از فهرست انتخاب شد."
            }
        }

        val dropdownLabels = listOf(
            "نوع کالا" to payload.optString("GoodTypeName"),
            "گروه کالا" to payload.optString("GoodTypeName"),
            "بسته بندی" to payload.optString("PackingTypeName"),
            "نوع فرستنده" to payload.optString("SenderTypeName"),
            "نوع گیرنده" to payload.optString("RecieverTypeName"),
            "شهر بارگیری" to payload.optString("LoadingCityName"),
            "شهر تخلیه" to payload.optString("OffLoadingCityName")
        )

        for ((label, value) in dropdownLabels) {
            if (value.isBlank() || containsPhrase(normalizedScreen, value)) continue
            val spinner = nodes.firstOrNull { node ->
                node.isVisibleToUser &&
                    (node.className?.toString()?.contains("Spinner", true) == true ||
                        (node.isClickable && normalize(nodeText(node)).contains(normalize(label))))
            }
            if (spinner != null && performClick(spinner)) {
                return "فهرست «" + label + "» باز شد تا گزینه درست انتخاب شود."
            }
        }
        return ""
    }

    private fun findNextAction(nodes: List<AccessibilityNodeInfo>, screen: String): String {
        val normalized = normalize(screen)
        if (containsPhrase(normalized, "تایید نهایی") ||
            containsPhrase(normalized, "ثبت نهایی") ||
            containsPhrase(normalized, "صدور باربرگ")) return ""

        val candidates = if (containsPhrase(normalized, "کالا")) {
            listOf("ذخیره کالا", "ثبت کالا", "ذخیره", "ادامه", "مرحله بعد", "بعدی")
        } else {
            listOf("مرحله بعد", "ادامه", "بعدی", "ذخیره اطلاعات", "ذخیره")
        }
        for (candidate in candidates) {
            if (nodes.any { normalize(nodeText(it)) == normalize(candidate) && it.isVisibleToUser }) {
                return candidate
            }
        }
        return ""
    }

    private fun isFinalReview(screen: String): Boolean {
        return containsPhrase(screen, "تایید نهایی") ||
            containsPhrase(screen, "تأیید نهایی") ||
            containsPhrase(screen, "ثبت نهایی باربرگ") ||
            containsPhrase(screen, "خلاصه باربرگ") ||
            containsPhrase(screen, "بازبینی باربرگ")
    }

    private fun isLoginScreen(screen: String): Boolean {
        val hasPassword = containsPhrase(screen, "رمز عبور") || containsPhrase(screen, "کلمه عبور")
        val hasLogin = containsPhrase(screen, "ورود") || containsPhrase(screen, "کد ملی")
        return hasPassword && hasLogin && !containsPhrase(screen, "بارنامه حقیقی شهری")
    }

    private fun clickLoginAction(nodes: List<AccessibilityNodeInfo>): Boolean {
        val labels = setOf("ورود", "ورود به سامانه", "ورود کاربران")
        val candidates = nodes.filter { node ->
            node.isVisibleToUser && node.isEnabled &&
                normalize(nodeText(node)).trim() in labels
        }.sortedByDescending { node ->
            (if (node.isClickable) 100 else 0) +
                (if (node.className?.toString()?.contains("Button", true) == true) 80 else 0) +
                (if (normalize(nodeText(node)).trim() == "ورود") 30 else 0)
        }
        for (node in candidates) {
            if (performClick(node)) return true
        }
        return false
    }

    private fun clickAnyText(nodes: List<AccessibilityNodeInfo>, phrases: List<String>): Boolean {
        for (phrase in phrases) {
            val expected = normalize(phrase)
            val candidates = nodes.filter { node ->
                node.isVisibleToUser && node.isEnabled &&
                    normalize(nodeText(node)).contains(expected)
            }.sortedByDescending { node ->
                (if (node.isClickable) 100 else 0) +
                    (if (node.className?.toString()?.contains("Button", true) == true) 20 else 0) +
                    (if (normalize(nodeText(node)) == expected) 10 else 0)
            }
            for (candidate in candidates) {
                if (performClick(candidate)) return true
            }
        }
        return false
    }

    private fun clickContinue(nodes: List<AccessibilityNodeInfo>): Boolean {
        return clickAnyText(
            nodes,
            listOf("ادامه", "ادامه فرایند", "ادامه فرآیند", "مرحله بعد", "بعدی")
        )
    }

    /**
     * Click a dropdown's visible label, not an item from its expanded list.
     * Exact label matching prevents a driver name or a plate option from
     * being mistaken for the dropdown control.
     */
    private fun clickDropdownLabel(
        nodes: List<AccessibilityNodeInfo>,
        labels: List<String>
    ): Boolean {
        val expected = labels.map(::normalize)
        val matches = nodes.filter { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@filter false
            val label = normalize(nodeText(node)).trim()
            label in expected || expected.any { label.startsWith("$it ") }
        }
        // The text and the down-arrow are often separate children in the same
        // dropdown. Click the nearest clickable container first, then its full
        // visible row so the arrow area is included.
        for (match in matches) {
            var parent = match.parent
            var depth = 0
            while (parent != null && depth < 8) {
                if (parent.isVisibleToUser && parent.isEnabled && parent.isClickable) {
                    if (performClick(parent)) return true
                }
                parent = parent.parent
                depth++
            }
            if (performClick(match)) return true
            parent = match.parent
            if (parent != null && tapNodeCenter(parent)) return true
        }
        return false
    }

    private fun tapNodeCenter(node: AccessibilityNodeInfo): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 24) return false
        return try {
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            if (!node.isVisibleToUser || rect.width() <= 0 || rect.height() <= 0) return false
            val path = Path().apply { moveTo(rect.exactCenterX(), rect.exactCenterY()) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 100))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (_: Exception) { false }
    }

    private fun clickText(nodes: List<AccessibilityNodeInfo>, phrase: String): Boolean {
        val expected = normalize(phrase)
        val node = nodes.firstOrNull {
            it.isVisibleToUser && normalize(nodeText(it)).contains(expected)
        } ?: return false
        return performClick(node)
    }

    private fun tryClickValue(nodes: List<AccessibilityNodeInfo>, value: String): Boolean {
        val expected = normalize(value).filterNot(Char::isWhitespace)
        if (expected.isBlank()) return false
        val node = nodes.firstOrNull { candidate ->
            if (!candidate.isVisibleToUser) return@firstOrNull false
            val text = normalize(nodeText(candidate)).filterNot(Char::isWhitespace)
            text == expected || (expected.length >= 5 && text.contains(expected))
        } ?: return false
        return performClick(node)
    }

    private fun tryClickExactValue(nodes: List<AccessibilityNodeInfo>, value: String): Boolean {
        val expected = normalize(value).filterNot(Char::isWhitespace)
        if (expected.isBlank()) return false
        val node = nodes.firstOrNull { candidate ->
            candidate.isVisibleToUser &&
                normalize(nodeText(candidate)).filterNot(Char::isWhitespace) == expected
        } ?: return false
        return performClick(node)
    }

    private fun performClick(node: AccessibilityNodeInfo): Boolean {
        // Some official-app WebViews expose the HTML button text as a non-clickable
        // accessibility node. Try ACTION_CLICK on the text node and its ancestors first.
        try {
            if (node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        } catch (_: Exception) { }

        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 7) {
            if (current.isEnabled && current.isClickable) {
                try {
                    if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                } catch (_: Exception) { }
            }
            current = current.parent
            depth++
        }

        // Last resort: tap the center of the matched visible control, not a guessed screen coordinate.
        if (android.os.Build.VERSION.SDK_INT < 24) return false
        return try {
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            if (!node.isVisibleToUser || rect.width() <= 0 || rect.height() <= 0) return false
            val x = rect.exactCenterX()
            val y = rect.exactCenterY()
            val path = Path().apply { moveTo(x, y) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (_: Exception) {
            false
        }
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo,
        output: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (depth > 24 || output.size > 1200) return
        if (node.isVisibleToUser) output.add(node)
        for (index in 0 until node.childCount) {
            val child = try { node.getChild(index) } catch (_: Exception) { null } ?: continue
            collectNodes(child, output, depth + 1)
        }
    }

    private fun nodeText(node: AccessibilityNodeInfo): String {
        val text = node.text?.toString().orEmpty()
        if (text.isNotBlank()) return text.trim()
        return node.contentDescription?.toString()?.trim().orEmpty()
    }

    private fun containsPhrase(source: String, phrase: String): Boolean {
        val target = normalize(phrase)
        return target.isNotBlank() && normalize(source).contains(target)
    }

    private fun normalize(value: String): String {
        return value
            .replace('ي', 'ی')
            .replace('ك', 'ک')
            .replace('۰', '0').replace('۱', '1').replace('۲', '2')
            .replace('۳', '3').replace('۴', '4').replace('۵', '5')
            .replace('۶', '6').replace('۷', '7').replace('۸', '8')
            .replace('۹', '9')
            .replace('٠', '0').replace('١', '1').replace('٢', '2')
            .replace('٣', '3').replace('٤', '4').replace('٥', '5')
            .replace('٦', '6').replace('٧', '7').replace('٨', '8')
            .replace('٩', '9')
            .replace('\u200c', ' ')
            .replace('\u200e', ' ')
            .replace('\u200f', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
            .lowercase()
    }

    // ---------- three-line menu ----------

    private val menuStrongHint = Regex("(drawer|hamburger|burger|menu|منو|☰|≡)", RegexOption.IGNORE_CASE)
    private val menuHint = Regex("(menu|drawer|hamburger|burger|navigation|nav_|toggle|منو|☰|≡)", RegexOption.IGNORE_CASE)

    /**
     * Tries to open the official app's drawer so the "بارنامه حقیقی" entry becomes visible.
     * Returns true while it is still working on it (the caller must not continue), false if the
     * label is not needed any more. Every attempt is throttled, counted and logged for diagnostics.
     */
    private fun openNavigationMenu(
        root: AccessibilityNodeInfo,
        nodes: List<AccessibilityNodeInfo>,
        screen: String
    ): Boolean {
        val attempts = prefs.getInt("menu_attempts", 0)
        val lastTry = prefs.getLong("menu_last_try", 0L)
        val now = System.currentTimeMillis()
        saveDiagnostics(nodes)
        if (attempts >= MAX_MENU_ATTEMPTS) {
            setStatus("منوی سه‌خطی پیدا یا باز نشد (" + attempts + " تلاش). منو را خودتان باز کنید و «بارنامه حقیقی» را بزنید؛ " +
                "سپس ادامه خودکار می‌شود. گزارش عیب‌یابی در برنامه ذخیره شد.", "menu_not_found", screen)
            return true
        }
        if (now - lastTry < MENU_RETRY_DELAY_MS) return true

        val candidates = menuCandidates(root, nodes)
        if (candidates.isEmpty()) {
            prefs.edit().putInt("menu_attempts", attempts + 1).putLong("menu_last_try", now).apply()
            setStatus("دکمه منوی سه‌خطی در صفحه اپ رسمی شناسایی نشد؛ تلاش " + (attempts + 1) + " از " + MAX_MENU_ATTEMPTS + ".",
                "menu_candidate_missing", screen)
            return true
        }
        // Rotate through candidates so a wrong guess (for example a bell icon) does not block the right one.
        val target = candidates[attempts % candidates.size]
        val clicked = performClick(target)
        prefs.edit().putInt("menu_attempts", attempts + 1).putLong("menu_last_try", now).apply()
        setStatus(
            if (clicked) "برای دیدن «بارنامه حقیقی»، دکمه منو زده شد (تلاش " + (attempts + 1) + "؛ نامزد " +
                ((attempts % candidates.size) + 1) + " از " + candidates.size + ")."
            else "کلیک روی دکمه منو انجام نشد (تلاش " + (attempts + 1) + ").",
            if (clicked) "menu_clicked" else "menu_click_failed", screen
        )
        return true
    }

    private fun menuCandidates(
        root: AccessibilityNodeInfo,
        nodes: List<AccessibilityNodeInfo>
    ): List<AccessibilityNodeInfo> {
        val named = nodes.filter { node ->
            val haystack = (node.contentDescription?.toString().orEmpty() + " " +
                node.text?.toString().orEmpty() + " " + node.viewIdResourceName.orEmpty())
            menuHint.containsMatchIn(haystack) && (node.isClickable || hasClickableAncestor(node))
        }
        // Strong hints (drawer / burger / menu) are tried before generic "navigation" ids, which may belong
        // to a bottom navigation bar.
        if (named.isNotEmpty()) return named.sortedBy { node ->
            val haystack = node.contentDescription?.toString().orEmpty() + " " +
                node.text?.toString().orEmpty() + " " + node.viewIdResourceName.orEmpty()
            if (menuStrongHint.containsMatchIn(haystack)) 0 else 1
        }

        // Fallback: small clickable icon-like controls near the top of the screen, right-most first
        // (the official app is right-to-left). Only visible controls are considered.
        val screenRect = android.graphics.Rect().also { root.getBoundsInScreen(it) }
        val density = resources.displayMetrics.density
        val topLimit = screenRect.top + (screenRect.height() * 0.18f).toInt()
        return nodes.filter { node ->
            if (!node.isClickable || !node.isEnabled || nodeText(node).length > 2) return@filter false
            val r = android.graphics.Rect().also { node.getBoundsInScreen(it) }
            r.bottom <= topLimit && r.width() >= 20 * density && r.height() >= 20 * density &&
                r.width() <= 80 * density && r.height() <= 80 * density
        }.sortedByDescending { node ->
            android.graphics.Rect().also { node.getBoundsInScreen(it) }.right
        }
    }

    private fun hasClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        var parent = node.parent
        var depth = 0
        while (parent != null && depth < 5) {
            if (parent.isClickable && parent.isEnabled) return true
            parent = parent.parent
            depth++
        }
        return false
    }

    /** Text dump of the visible controls so a failure can be analysed without guessing. */
    private fun saveDiagnostics(nodes: List<AccessibilityNodeInfo>) {
        val lines = nodes.take(70).map { node ->
            val r = android.graphics.Rect().also { node.getBoundsInScreen(it) }
            (node.className?.toString()?.substringAfterLast('.') ?: "?") +
                " | id=" + (node.viewIdResourceName ?: "-") +
                " | text=" + node.text?.toString().orEmpty().take(40) +
                " | desc=" + node.contentDescription?.toString().orEmpty().take(40) +
                " | click=" + node.isClickable +
                " | [" + r.left + "," + r.top + "," + r.right + "," + r.bottom + "]"
        }
        prefs.edit().putString("diagnostics", lines.joinToString("\n")).apply()
    }

    private fun markAttempt(status: String) {
        val fingerprint = prefs.getString("current_fingerprint", "").orEmpty()
        if (fingerprint.isBlank()) return
        try {
            val db = ir.barbarg.auto.data.LocalDatabase(applicationContext)
            try { db.setAttemptStatus(fingerprint, status) } finally { db.close() }
        } catch (_: Exception) { }
    }

    private fun setStatus(message: String, stage: String, screen: String) {
        if (message == lastStatus) return
        lastStatus = message
        prefs.edit()
            .putString("status", message)
            .putString("stage", stage)
            .putString("last_screen", screen.take(1800))
            .putLong("status_at", System.currentTimeMillis())
            .apply()
    }
}
