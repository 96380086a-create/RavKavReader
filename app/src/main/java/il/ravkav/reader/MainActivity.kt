package il.ravkav.reader

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import il.ravkav.reader.card.CalypsoReader
import il.ravkav.reader.card.CardDump
import il.ravkav.reader.card.NotCalypsoException
import il.ravkav.reader.card.RavKavCard
import il.ravkav.reader.card.RavKavContract
import il.ravkav.reader.card.RavKavEvent
import il.ravkav.reader.card.RavKavLookup
import il.ravkav.reader.card.RavKavParser
import il.ravkav.reader.card.Sfi
import il.ravkav.reader.card.toHex
import java.io.IOException
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity(), NfcAdapter.ReaderCallback {

    private var nfc: NfcAdapter? = null
    @Volatile private var reading = false
    private var card: RavKavCard? = null
    private var showPersonal = false
    private var showRaw = false

    private lateinit var pal: Palette
    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var scroll: ScrollView

    // ---------- מחזור חיים ----------

    private var failed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val previousCrash = App.takeCrash(this)
        try {
            pal = Palette.of(isNight())
            nfc = runCatching { NfcAdapter.getDefaultAdapter(this) }.getOrNull()
            buildShell()

            if (previousCrash != null) {
                showError("האפליקציה נסגרה בפעם הקודמת עקב שגיאה", previousCrash)
            } else {
                val last = runCatching { DumpStore.load(this)?.let { RavKavParser.parse(it) } }.getOrNull()
                if (last != null) showCard(last, fromCache = true) else showIdle()
            }
            handleIntent(intent)
        } catch (e: Throwable) {
            fatal(e)
        }
    }

    /** מסך חירום פשוט – מוצג אם משהו נכשל בבניית המסך */
    private fun fatal(e: Throwable) {
        failed = true
        App.saveCrash(this, e)
        val details = App.takeCrash(this) ?: e.stackTraceToString()
        val tv = TextView(this).apply {
            text = "אירעה שגיאה בפתיחת האפליקציה.\nנא לשלוח את הטקסט הבא למפתח:\n\n$details"
            setTextIsSelectable(true)
            setPadding(40, 140, 40, 140)
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.WHITE)
        }
        val sv = ScrollView(this).apply { addView(tv) }
        setContentView(sv)
        tv.setOnLongClickListener { shareText("שגיאה – קורא רב-קו", details); true }
    }

    private fun showError(titleText: String, details: String) {
        content.removeAllViews()
        val box = section()
        box.addView(title(titleText))
        box.addView(text("נא לשלוח למפתח את פרטי השגיאה בכפתור למטה. אחר כך אפשר להמשיך להשתמש באפליקציה.", 14f, pal.sub))
        box.addView(mono(details).apply { maxLines = 40 })
        box.addView(button("שליחת פרטי השגיאה") { shareText("שגיאה – קורא רב-קו", details) }.withMargin())
        box.addView(button("המשך") { showIdle() }.withMargin())
        content.addView(box)
    }

    private fun shareText(subject: String, body: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
        }
        startActivity(Intent.createChooser(send, "שליחה"))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (failed) return
        try { resumeReader() } catch (e: Throwable) { fatal(e) }
    }

    private fun resumeReader() {
        val a = nfc
        when {
            a == null -> setStatus("למכשיר אין NFC", error = true)
            !a.isEnabled -> setStatus("ה-NFC כבוי – יש להפעיל אותו בהגדרות", error = true)
            else -> {
                val extras = Bundle().apply { putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 300) }
                a.enableReaderMode(
                    this, this,
                    NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
                        NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK,
                    extras,
                )
                if (!reading) setStatus("מוכן – קרבו את הכרטיס לגב הטלפון")
            }
        }
        if (card == null && content.childCount == 0) showIdle()
    }

    override fun onPause() {
        super.onPause()
        runCatching { nfc?.disableReaderMode(this) }
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        if (intent.action != NfcAdapter.ACTION_TECH_DISCOVERED && intent.action != NfcAdapter.ACTION_TAG_DISCOVERED) return
        val tag: Tag? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
        }
        if (tag != null) thread { onTagDiscovered(tag) }
    }

    // ---------- קריאת הכרטיס (רץ ב-thread נפרד) ----------

    override fun onTagDiscovered(tag: Tag) {
        if (reading) return
        reading = true
        val uid = tag.id?.toHex().orEmpty()
        runOnUiThread {
            setStatus("קורא את הכרטיס… נא לא להזיז")
            progress.visibility = View.VISIBLE
            progress.isIndeterminate = true
        }
        try {
            val iso = IsoDep.get(tag) ?: throw NotCalypsoException()
            iso.use {
                it.connect()
                it.timeout = 2500
                val dump = CalypsoReader({ apdu -> it.transceive(apdu) }, uid).read { done, total ->
                    runOnUiThread {
                        progress.isIndeterminate = false
                        progress.max = total
                        progress.progress = done
                    }
                }
                val parsed = RavKavParser.parse(dump)
                DumpStore.save(this, dump)
                runOnUiThread {
                    scroll.performHapticFeedback(
                        if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM
                        else HapticFeedbackConstants.LONG_PRESS
                    )
                    showCard(parsed, fromCache = false)
                }
            }
        } catch (e: NotCalypsoException) {
            runOnUiThread { setStatus("זה לא כרטיס רב-קו (או שהכרטיס לא נתמך)", error = true) }
        } catch (e: IOException) {
            runOnUiThread { setStatus("הקשר עם הכרטיס נותק. החזיקו את הכרטיס צמוד ונסו שוב", error = true) }
        } catch (e: Exception) {
            runOnUiThread { setStatus("שגיאה: ${e.message ?: e.javaClass.simpleName}", error = true) }
        } finally {
            reading = false
            runOnUiThread { progress.visibility = View.GONE }
        }
    }

    // ---------- מסגרת המסך ----------

    private fun buildShell() {
        window.statusBarColor = pal.header
        window.navigationBarColor = pal.bg

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bg)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.header)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        header.addView(text("קורא רב-קו", 20f, Color.WHITE, bold = true))
        status = text("", 13f, 0xE6FFFFFF.toInt())
        header.addView(status)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.GONE
            isIndeterminate = true
        }
        header.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        root.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        scroll = ScrollView(this).apply { isFillViewport = true }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(16))
        }
        scroll.addView(content, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // התאמה לתצוגה מקצה לקצה (חובה מאנדרואיד 15 ומעלה)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val top: Int; val bottom: Int; val left: Int; val right: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                top = b.top; bottom = b.bottom; left = b.left; right = b.right
            } else {
                @Suppress("DEPRECATION")
                run { top = insets.systemWindowInsetTop; bottom = insets.systemWindowInsetBottom; left = insets.systemWindowInsetLeft; right = insets.systemWindowInsetRight }
            }
            header.setPadding(dp(16) + left, dp(12) + top, dp(16) + right, dp(12))
            scroll.setPadding(left, 0, right, bottom)
            scroll.clipToPadding = false
            insets
        }
        setContentView(root)
        // צבע אייקוני שורת המצב – רק אחרי setContentView (לפני כן החלון עדיין לא קיים)
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching {
                window.insetsController?.setSystemBarsAppearance(
                    if (pal.night) 0 else WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS or WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                )
            }
        }
    }

    private fun setStatus(msg: String, error: Boolean = false) {
        status.text = if (error) "⚠ $msg" else msg
    }

    // ---------- מסך פתיחה ----------

    private fun showIdle() {
        content.removeAllViews()
        val box = section()
        box.gravity = Gravity.CENTER_HORIZONTAL
        box.addView(text("📲", 56f, pal.text).apply { gravity = Gravity.CENTER })
        box.addView(text("קרבו את כרטיס הרב-קו לגב הטלפון", 17f, pal.text, bold = true).apply { gravity = Gravity.CENTER })
        box.addView(text(
            "החזיקו את הכרטיס צמוד ויציב עד לסיום הקריאה (כשנייה). " +
                "בג'לי סטאר אזור ה-NFC נמצא בחלק העליון של גב המכשיר.",
            14f, pal.sub,
        ).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, dp(6)) })
        val a = nfc
        if (a != null && !a.isEnabled) {
            box.addView(button("פתיחת הגדרות NFC") { startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) })
        }
        if (a == null) box.addView(text("לא נמצא רכיב NFC במכשיר.", 15f, pal.bad, bold = true).apply { gravity = Gravity.CENTER })
        content.addView(box)
        content.addView(note("הקריאה מתבצעת במכשיר בלבד. האפליקציה אינה דורשת הרשאת אינטרנט ואינה שולחת מידע."))
    }

    // ---------- הצגת הכרטיס ----------

    private fun showCard(c: RavKavCard, fromCache: Boolean) {
        card = c
        content.removeAllViews()
        val today = LocalDate.now(RavKavParser.ZONE)
        setStatus(
            if (fromCache) "קריאה אחרונה: ${DT.format(java.time.Instant.ofEpochMilli(c.dump.readAtMillis).atZone(RavKavParser.ZONE))} – קרבו כרטיס לרענון"
            else if (c.dump.partial) "נקרא חלקית – הכרטיס הורחק מוקדם מדי"
            else "הכרטיס נקרא בהצלחה"
        )

        // סיכום יתרה
        val total = c.totalBalanceAgorot
        val active = c.contracts.filter { it.counterUse != 3 && it.isActive(today) }
        val hero = section(pal.header)
        hero.addView(text("ערך צבור", 14f, 0xE6FFFFFF.toInt()))
        hero.addView(text(if (total != null) money(total) else "—", 34f, Color.WHITE, bold = true))
        hero.addView(text(
            when (active.size) {
                0 -> "אין חוזים פעילים נוספים"
                1 -> "חוזה פעיל נוסף אחד"
                else -> "${active.size} חוזים פעילים נוספים"
            }, 13f, 0xE6FFFFFF.toInt(),
        ))
        content.addView(hero)

        if (!c.isRavKav) {
            content.addView(note("שימו לב: מזהה הרשת בכרטיס (0x${"%X".format(c.networkId)}) אינו של רב-קו. ייתכן שהפענוח אינו מדויק."))
        }

        // פרטי הכרטיס
        val info = section()
        info.addView(title("פרטי הכרטיס"))
        info.addView(row("מספר כרטיס", c.serial?.toString() ?: "לא זמין"))
        info.addView(row("סוג", if (c.isPersonal) "אישי" else "אנונימי"))
        info.addView(row("תאריך הנפקה", c.issueDate.fmt()))
        info.addView(row("תוקף הכרטיס", c.validUntil.fmt() + validity(c.validUntil, today)))
        c.manufactureDate?.let { info.addView(row("תאריך ייצור השבב", it.fmt())) }
        info.addView(row("מספר יישום", c.applicationNumber.toString()))
        info.addView(row("רשת", "0x" + "%X".format(c.networkId)))
        content.addView(info)

        // בעל הכרטיס
        if (c.isPersonal || c.profiles.isNotEmpty()) {
            val h = section()
            h.addView(title("בעל הכרטיס"))
            if (c.isPersonal) {
                h.addView(row("מספר זהות", if (showPersonal) c.holderId.toString() else mask(c.holderId.toString())))
                h.addView(row("תאריך לידה", if (showPersonal) c.birthDate.fmt() else "••/••/••••"))
            }
            c.profiles.forEach { p ->
                h.addView(row("פרופיל", RavKavLookup.profile(p.code) + (p.validUntil?.let { " – עד ${it.fmt()}" } ?: "")))
            }
            if (c.isPersonal) {
                h.addView(button(if (showPersonal) "הסתרת פרטים אישיים" else "הצגת פרטים אישיים") {
                    showPersonal = !showPersonal; showCard(c, fromCache)
                })
            }
            content.addView(h)
        }

        // חוזים
        val cs = section()
        cs.addView(title("חוזים (${c.contracts.size})"))
        if (c.contracts.isEmpty()) cs.addView(text(
            if (c.dump.files.containsKey(Sfi.CONTRACTS)) "קובץ החוזים נקרא אך הוא ריק"
            else "לא הצלחתי לקרוא את קובץ החוזים מהכרטיס. נא לשתף את הנתונים (כפתור למטה) ולשלוח למפתח.",
            14f, pal.sub))
        c.contracts.sortedByDescending { it.isActive(today) }.forEach { cs.addView(contractView(it, today)) }
        content.addView(cs)

        // נסיעות
        val ev = section()
        ev.addView(title("פעולות אחרונות (${c.events.size})"))
        if (c.events.isEmpty()) ev.addView(text("אין פעולות שמורות בכרטיס", 14f, pal.sub))
        c.events.forEach { ev.addView(eventView(it)) }
        ev.addView(text("הכרטיס שומר רק את הפעולות האחרונות. היסטוריה מלאה זמינה באתר רב-קו.", 12f, pal.sub).apply { setPadding(0, dp(6), 0, 0) })
        content.addView(ev)

        // פעולות
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(button("שיתוף הנתונים") { share(c) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        actions.addView(button(if (showRaw) "הסתרת נתונים גולמיים" else "נתונים גולמיים") {
            showRaw = !showRaw; showCard(c, fromCache)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        content.addView(actions, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

        if (showRaw) content.addView(rawView(c))
    }

    private fun contractView(k: RavKavContract, today: LocalDate): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(pal.inner, 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val active = k.isActive(today)
        val head = when {
            k.balanceAgorot != null -> "ערך צבור: ${money(k.balanceAgorot!!)}"
            k.tripsLeft != null -> "כרטיסייה: ${k.tripsLeft} נסיעות"
            else -> "חוזה תקופתי / הנחה"
        }
        box.addView(text("$head  ${if (active) "✅" else "⛔"}", 15f, pal.text, bold = true))
        box.addView(row("סטטוס", if (active) "פעיל" else "לא פעיל / פג תוקף", compact = true))
        box.addView(row("מפעיל", RavKavLookup.operator(k.provider), compact = true))
        box.addView(row("סוג", "${RavKavLookup.counterUse(k.counterUse)} (תעריף ${k.tariff})", compact = true))
        k.start?.let { box.addView(row("בתוקף מ-", it.fmt(), compact = true)) }
        k.end?.let { box.addView(row("בתוקף עד", it.fmt(), compact = true)) }
        k.saleDate?.let { box.addView(row("נרכש", it.fmt(), compact = true)) }
        if (k.counter != null && k.balanceAgorot == null && k.tripsLeft == null && k.counter != 0) {
            box.addView(row("מונה", k.counter.toString(), compact = true))
        }
        box.addView(row("מס' חוזה בכרטיס", k.index.toString(), compact = true))
        return box.withMargin()
    }

    private fun eventView(e: RavKavEvent): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(pal.inner, 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val icon = RavKavLookup.transportIcon(e.transport, e.type)
        val headline = buildString {
            append(icon).append(' ')
            append(RavKavLookup.eventType(e.type))
            if (e.type != 13 && e.transport != 0) append(" · ").append(RavKavLookup.transport(e.transport))
        }
        box.addView(text(headline, 15f, pal.text, bold = true))
        box.addView(text(e.time?.let { DT.format(it) } ?: "זמן לא ידוע", 13f, pal.sub))
        box.addView(row("מפעיל", if (e.type == 13 && e.provider == 0x19) "טעינה באפליקציה" else RavKavLookup.operator(e.provider), compact = true))
        e.displayRoute?.let { box.addView(row("קו", it.toString(), compact = true)) }
        e.location?.takeIf { it != 0 }?.let { box.addView(row("תחנה / מיקום", it.toString(), compact = true)) }
        e.vehicle?.takeIf { it != 0 }?.let { box.addView(row("רכב", it.toString(), compact = true)) }
        e.priceAgorot?.let { box.addView(row(if (e.type == 13) "סכום" else "מחיר", money(it), compact = true)) }
        if (e.contractPointer != 0) box.addView(row("חוזה שנוצל", "מס' ${e.contractPointer}", compact = true))
        if (e.transfer) box.addView(row("מעבר", "כן – נסיעת המשך", compact = true))
        e.firstStamp?.takeIf { e.transfer && it != e.time }?.let { box.addView(row("תיקוף ראשון", DT.format(it), compact = true)) }
        if (e.special) box.addView(row("סוג רשומה", "אירוע מיוחד", compact = true))
        return box.withMargin()
    }

    private fun rawView(c: RavKavCard): View {
        val box = section()
        box.addView(title("נתונים גולמיים"))
        box.addView(mono("UID: ${c.dump.uid}\nFCI: ${c.dump.fci?.toHex() ?: "-"}\nCLA: %02X".format(c.dump.cla)))
        c.dump.files.forEach { (sfi, recs) ->
            box.addView(text("SFI %02X – %s".format(sfi, Sfi.name(sfi)), 13f, pal.text, bold = true).apply { setPadding(0, dp(8), 0, 0) })
            box.addView(mono(recs.mapIndexed { i, r -> "#${i + 1} ${r.toHex()}" }.joinToString("\n")))
        }
        if (c.dump.apduLog.isNotEmpty()) {
            box.addView(text("יומן תקשורת: ${c.dump.apduLog.size} פקודות (נכלל בשיתוף)", 13f, pal.sub).apply { setPadding(0, dp(8), 0, 0) })
        }
        c.contracts.forEach { k ->
            box.addView(text("חוזה ${k.index} – שדות", 13f, pal.text, bold = true).apply { setPadding(0, dp(8), 0, 0) })
            box.addView(mono(k.fields.entries.joinToString("\n") { "${it.key} = ${it.value}" }))
        }
        c.events.forEachIndexed { i, e ->
            box.addView(text("אירוע ${i + 1} – שדות", 13f, pal.text, bold = true).apply { setPadding(0, dp(8), 0, 0) })
            box.addView(mono(e.fields.entries.joinToString("\n") { "${it.key} = ${it.value}" }))
        }
        return box
    }

    // ---------- שיתוף ----------

    private fun share(c: RavKavCard) {
        val today = LocalDate.now(RavKavParser.ZONE)
        val sb = StringBuilder()
        sb.appendLine("דוח כרטיס רב-קו")
        sb.appendLine("נקרא: ${DT.format(java.time.Instant.ofEpochMilli(c.dump.readAtMillis).atZone(RavKavParser.ZONE))}")
        sb.appendLine("מספר כרטיס: ${c.serial ?: "-"}")
        sb.appendLine("סוג: ${if (c.isPersonal) "אישי" else "אנונימי"}")
        sb.appendLine("תוקף: ${c.validUntil.fmt()}")
        if (c.isPersonal && showPersonal) {
            sb.appendLine("ת\"ז: ${c.holderId}")
            sb.appendLine("תאריך לידה: ${c.birthDate.fmt()}")
        }
        c.totalBalanceAgorot?.let { sb.appendLine("ערך צבור: ${money(it)}") }
        sb.appendLine()
        sb.appendLine("חוזים:")
        c.contracts.forEach { k ->
            sb.appendLine("• #${k.index} ${RavKavLookup.counterUse(k.counterUse)} | ${RavKavLookup.operator(k.provider)} | " +
                "${k.start.fmt()} – ${k.end.fmt()} | ${if (k.isActive(today)) "פעיל" else "לא פעיל"}" +
                (k.balanceAgorot?.let { " | ${money(it)}" } ?: "") + (k.tripsLeft?.let { " | $it נסיעות" } ?: ""))
        }
        sb.appendLine()
        sb.appendLine("פעולות אחרונות:")
        c.events.forEach { e ->
            sb.appendLine("• ${e.time?.let { DT.format(it) } ?: "-"} | ${RavKavLookup.eventType(e.type)} | " +
                "${RavKavLookup.transport(e.transport)} | ${RavKavLookup.operator(e.provider)}" +
                (e.displayRoute?.let { " | קו $it" } ?: "") + (e.priceAgorot?.let { " | ${money(it)}" } ?: ""))
        }
        val hideEnv = c.isPersonal && !showPersonal
        sb.appendLine()
        sb.appendLine("נתונים גולמיים${if (hideEnv) " (קובץ הסביבה עם הפרטים האישיים הושמט)" else ""}:")
        sb.appendLine("גרסה ${BuildConfigInfo.version(this)} | ${Build.MANUFACTURER} ${Build.MODEL} | API ${Build.VERSION.SDK_INT}")
        sb.appendLine("FCI ${c.dump.fci?.toHex() ?: "-"}")
        c.dump.files.forEach { (sfi, recs) ->
            if (hideEnv && sfi == Sfi.ENVIRONMENT) sb.appendLine("SFI 07 – הושמט (${recs.size} רשומות)")
            else recs.forEachIndexed { i, r -> sb.appendLine("SFI %02X #%d %s".format(sfi, i + 1, r.toHex())) }
        }
        if (c.dump.apduLog.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("יומן תקשורת (${c.dump.apduLog.size}):")
            c.dump.apduLog.forEach { line ->
                if (line.startsWith("§")) sb.appendLine(if (hideEnv) "[רשומה אישית הושמטה]" else line.drop(1))
                else sb.appendLine(line)
            }
        } else {
            sb.appendLine("(יומן תקשורת זמין רק מיד אחרי קריאה חדשה)")
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "רב-קו ${c.serial ?: ""}")
            putExtra(Intent.EXTRA_TEXT, sb.toString())
        }
        startActivity(Intent.createChooser(send, "שיתוף נתוני הכרטיס"))
    }

    // ---------- רכיבי תצוגה ----------

    private fun section(bg: Int = pal.card): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(bg, 14)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        elevation = dp(1).toFloat()
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
    }

    private fun View.withMargin(): View = apply {
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }
    }

    private fun title(s: String) = text(s, 16f, pal.accent, bold = true).apply { setPadding(0, 0, 0, dp(4)) }

    private fun note(s: String) = text(s, 12f, pal.sub).apply {
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(4), dp(8), dp(8))
    }

    private fun row(label: String, value: String, compact: Boolean = false): View {
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(if (compact) 1 else 3), 0, dp(if (compact) 1 else 3))
        }
        l.addView(text(label, if (compact) 13f else 14f, pal.sub), LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.42f))
        l.addView(text(value, if (compact) 13f else 14f, pal.text, bold = !compact).apply {
            textDirection = View.TEXT_DIRECTION_ANY_RTL
            setTextIsSelectable(true)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.58f))
        return l
    }

    private fun mono(s: String) = text(s, 11f, pal.text).apply {
        typeface = Typeface.MONOSPACE
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        textDirection = View.TEXT_DIRECTION_LTR
        setTextIsSelectable(true)
        background = rounded(pal.inner, 8)
        setPadding(dp(8), dp(6), dp(8), dp(6))
        ellipsize = null
    }

    private fun text(s: String, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        background = rounded(pal.accent, 10)
        stateListAnimator = null
        setPadding(dp(10), dp(8), dp(10), dp(8))
        minHeight = dp(44)
        setOnClickListener { onClick() }
    }

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun isNight() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun validity(d: LocalDate?, today: LocalDate) = when {
        d == null -> ""
        d.isBefore(today) -> " (פג)"
        else -> " ✓"
    }

    private fun mask(s: String) = if (s.length <= 3) "•••" else "•".repeat(s.length - 3) + s.takeLast(3)

    private fun money(agorot: Int) = String.format(Locale.US, "₪%.2f", agorot / 100.0)

    private fun LocalDate?.fmt() = this?.format(D) ?: "—"

    data class Palette(
        val night: Boolean, val bg: Int, val card: Int, val inner: Int,
        val text: Int, val sub: Int, val accent: Int, val header: Int, val bad: Int,
    ) {
        companion object {
            fun of(night: Boolean) = if (night) Palette(
                true, 0xFF101414.toInt(), 0xFF1B2222.toInt(), 0xFF243030.toInt(),
                0xFFECF2F1.toInt(), 0xFF9FB0AE.toInt(), 0xFF2BB3A3.toInt(), 0xFF0E6B62.toInt(), 0xFFFF7A70.toInt(),
            ) else Palette(
                false, 0xFFF1F5F4.toInt(), 0xFFFFFFFF.toInt(), 0xFFF0F5F4.toInt(),
                0xFF15201F.toInt(), 0xFF5D6E6C.toInt(), 0xFF0F766E.toInt(), 0xFF0F766E.toInt(), 0xFFC0392B.toInt(),
            )
        }
    }

    companion object {
        private val D: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")
        private val DT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
    }
}
