package tato

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small, local-only diagnostics sink used while testing a device build.
 *
 * The file is kept inside noBackupFilesDir so it never enters Android backup,
 * and entries contain component names plus exception types rather than tokens
 * or request payloads. The test-session script also captures logcat beside it.
 */
internal object TatoDiagnostics {
    const val TAG = "TatoRecord"
    private const val MAX_BYTES = 2L * 1024 * 1024
    private val lock = Any()
    private val clock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
    @Volatile private var file: File? = null
    @Volatile private var previousHandler: Thread.UncaughtExceptionHandler? = null

    fun install(context: Context) {
        val output = File(context.noBackupFilesDir, "diagnostics/tatorecord.log")
        output.parentFile?.mkdirs()
        file = output
        if (previousHandler == null) {
            previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, failure ->
                error("uncaught", "thread=${thread.name}", failure)
                previousHandler?.uncaughtException(thread, failure)
            }
        }
        info("app", "started package=${context.packageName} sdk=${android.os.Build.VERSION.SDK_INT}")
    }

    fun info(component: String, message: String) = write(Log.INFO, component, message, null)

    fun error(component: String, message: String, failure: Throwable? = null) =
        write(Log.ERROR, component, message, failure)

    private fun write(priority: Int, component: String, message: String, failure: Throwable?) {
        val safeComponent = component.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val safeMessage = message.replace(Regex("[\\r\\n]+"), " ").take(1000)
        val suffix = failure?.let { " ${it.javaClass.simpleName}: ${it.message.orEmpty().replace(Regex("[\\r\\n]+"), " ").take(500)}" }.orEmpty()
        val line = "${clock.format(Date())} ${Thread.currentThread().name} $safeComponent $safeMessage$suffix"
        // Diagnostics must never break the caller, including on hosts without android.util.Log.
        runCatching { Log.println(priority, TAG, line) }
        val target = file ?: return
        synchronized(lock) {
            runCatching {
                if (target.length() > MAX_BYTES) {
                    val rotated = File(target.parentFile, "${target.name}.1")
                    rotated.delete()
                    target.renameTo(rotated)
                }
                target.appendText(line + "\n", Charsets.UTF_8)
            }
        }
    }
}
