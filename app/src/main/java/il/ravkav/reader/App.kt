package il.ravkav.reader

import android.app.Application
import android.content.Context
import android.os.Build

/** תופס קריסות ושומר את פרטי השגיאה, כדי להציג אותם בפתיחה הבאה */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { saveCrash(this, e) }
            previous?.uncaughtException(t, e)
        }
    }

    companion object {
        private const val PREFS = "crash"

        fun saveCrash(ctx: Context, e: Throwable) {
            val text = buildString {
                appendLine("גרסה: ${BuildConfigInfo.version(ctx)} | אנדרואיד ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                appendLine("מכשיר: ${Build.MANUFACTURER} ${Build.MODEL}")
                appendLine()
                append(e.stackTraceToString().take(6000))
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("last", text).commit()
        }

        fun takeCrash(ctx: Context): String? {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val s = p.getString("last", null)
            if (s != null) p.edit().remove("last").commit()
            return s
        }
    }
}

object BuildConfigInfo {
    fun version(ctx: Context): String = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
    }.getOrNull() ?: "?"
}
