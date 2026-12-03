package com.lagradost.shiro.utils

import android.content.Context
import android.os.Build
import android.os.Looper
import com.lagradost.shiro.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight, always-on (debug AND release) crash / error log.
 *
 * Unlike [com.lagradost.shiro.utils.mvvm.logError], which only prints to Logcat in debug
 * builds, this persists a rolling text log to app-private storage so users can view, save
 * or share it from Settings -> History -> Error log, even in a release build where nobody
 * is attached with a debugger/logcat.
 */
object ErrorLogger {
    private const val LOG_DIR_NAME = "logs"
    private const val LOG_FILE_NAME = "error_log.txt"

    // Keep the log from growing forever; trims oldest entries once exceeded.
    private const val MAX_LOG_SIZE_BYTES = 1_000_000L // ~1 MB

    private var appContext: Context? = null
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext ?: context

        installHandler()
    }

    private var handler: Thread.UncaughtExceptionHandler? = null
    private var lastLogged: Throwable? = null

    /**
     * Wraps the current default handler. Call again after ACRA is initialised: ACRA installs its own handler that
     * ends the process after reporting, so ours must be the outermost one for worker-thread failures to be survivable.
     */
    @Synchronized
    fun installHandler() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        if (previousHandler != null && previousHandler === handler) return
        val h = Thread.UncaughtExceptionHandler { thread, throwable ->
            // A failure on a worker thread (network/API/login/extension callbacks) must not take the whole
            // app down: log it and let the thread die. Main-thread crashes and OOM stay fatal.
            val recoverable = thread !== Looper.getMainLooper().thread && throwable !is OutOfMemoryError
            try {
                if (lastLogged !== throwable) {
                    lastLogged = throwable
                    log(throwable, fatal = !recoverable)
                }
            } catch (_: Throwable) {
                // Never let the logger itself interfere with the crash handling chain.
            }
            if (!recoverable) previousHandler?.uncaughtException(thread, throwable)
        }
        handler = h
        Thread.setDefaultUncaughtExceptionHandler(h)
    }

    private fun logFile(): File? {
        val context = appContext ?: return null
        val dir = File(context.filesDir, LOG_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, LOG_FILE_NAME)
    }

    @Synchronized
    fun log(throwable: Throwable, tag: String? = null, fatal: Boolean = false) {
        try {
            val file = logFile() ?: return
            val header = buildString {
                append("---- ")
                append(dateFormat.format(Date()))
                if (fatal) append(" [FATAL]")
                if (tag != null) append(" [$tag]")
                append(" ----\n")
            }
            file.appendText(header + throwable.stackTraceToString() + "\n\n")
            trimIfNeeded(file)
        } catch (_: Throwable) {
            // A logging failure must never cause a crash of its own.
        }
    }

    private fun trimIfNeeded(file: File) {
        if (file.length() <= MAX_LOG_SIZE_BYTES) return
        val text = file.readText()
        file.writeText(text.takeLast(MAX_LOG_SIZE_BYTES.toInt()))
    }

    fun deviceInfoHeader(): String {
        return "App version: ${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE})\n" +
                "Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n" +
                "Device: ${Build.MANUFACTURER} ${Build.MODEL}\n"
    }

    fun getLogText(): String {
        val text = try {
            logFile()?.takeIf { it.exists() }?.readText().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        return text.ifBlank { "No errors have been logged yet." }
    }

    /**
     * Masks credentials/tokens/identifiers before log text is viewed, copied,
     * exported or shared — a stack trace can carry request URLs and headers.
     */
    fun scrub(text: String): String {
        var s = text
        val replacements = listOf(
            // Bearer/authorization headers
            Regex("(?i)authorization\\s*[:=]\\s*(?:bearer\\s+|basic\\s+)?\\S{4,}") to "authorization=<redacted>",
            Regex("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]{8,}") to "bearer <redacted>",
            // Secret-ish query params / form fields (token=, password=, key=, ...)
            Regex("(?i)\\b(key|token|secret|password|passwd|pwd|auth|session|cookie|sid|csrf|api_?key|access_token|refresh_token|sig|signature)=([^&\\s\"']{3,})") to "$1=<redacted>",
            // URL userinfo  https://user:pass@host
            Regex("://[^/\\s:@]{1,64}:[^/\\s@]{1,64}@") to "://<creds>@",
            // JWTs and long opaque hex/base64 blobs
            Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{5,}") to "<jwt>",
            Regex("\\b[0-9a-f]{40,}\\b") to "<hex>",
            Regex("\\b[A-Za-z0-9+/]{44,}={0,2}\\b") to "<blob>",
            // Email addresses
            Regex("\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b") to "<email>",
        )
        for ((re, rep) in replacements) s = re.replace(s, rep)
        return s
    }

    /** Redacted copy for FileProvider sharing — the raw file itself never leaves. */
    fun redactedShareFile(): File? {
        val context = appContext ?: return null
        val raw = getLogText()
        if (raw.isBlank()) return null
        val dir = File(context.cacheDir, LOG_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        val f = File(dir, LOG_FILE_NAME)
        return try {
            f.writeText(deviceInfoHeader() + "\n" + scrub(raw))
            f
        } catch (_: Throwable) {
            null
        }
    }

    fun getLogFile(): File? = logFile()?.takeIf { it.exists() && it.length() > 0 }

    @Synchronized
    fun clear() {
        try {
            logFile()?.let { if (it.exists()) it.writeText("") }
        } catch (_: Throwable) {
        }
    }
}
