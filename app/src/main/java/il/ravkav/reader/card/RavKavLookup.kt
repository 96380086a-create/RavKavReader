package il.ravkav.reader.card

/** טבלאות תרגום לקודים שבכרטיס. קוד לא מוכר מוצג כמספר. */
object RavKavLookup {
    const val EGGED = 3

    // קודי מפעילים לפי מספור משרד התחבורה (זהה לקובצי ה-GTFS)
    private val OPERATORS = mapOf(
        2 to "רכבת ישראל",
        3 to "אגד",
        4 to "אגד תעבורה",
        5 to "דן",
        8 to "גי.בי.טורס",
        14 to "נתיב אקספרס",
        15 to "מטרופולין",
        16 to "סופרבוס",
        18 to "קווים",
        20 to "כרמלית",
        21 to "סיטיפס (רכבת קלה ירושלים)",
        23 to "גלים",
        24 to "מועצה אזורית גולן",
        25 to "אפיקים",
        31 to "דן בדרום",
        32 to "דן באר שבע",
        34 to "תנופה",
        35 to "בית שמש אקספרס",
        37 to "אקסטרה",
    )

    fun operator(code: Int): String = OPERATORS[code]?.let { "$it" } ?: "מפעיל מס' $code"

    fun transport(code: Int): String = when (code) {
        0 -> "לא צוין"
        1 -> "אוטובוס"
        2 -> "אוטובוס בינעירוני"
        3 -> "מטרו"
        4 -> "רכבת קלה"
        5 -> "רכבת"
        6 -> "מעבורת"
        8 -> "חניה"
        9 -> "מונית"
        11 -> "טעינה"
        else -> "אמצעי $code"
    }

    fun transportIcon(code: Int, type: Int): String = when {
        type == 13 || code == 11 -> "💳"
        code == 1 || code == 2 -> "🚌"
        code == 3 -> "🚇"
        code == 4 -> "🚊"
        code == 5 -> "🚆"
        code == 6 -> "⛴"
        code == 9 -> "🚕"
        else -> "🎫"
    }

    fun eventType(type: Int): String = when (type) {
        1 -> "תיקוף / עלייה"
        2 -> "יציאה"
        3 -> "בדיקה"
        4 -> "בדיקה – עלייה"
        5 -> "בדיקה – יציאה"
        6 -> "תיקוף במעבר"
        7 -> "יציאה במעבר"
        9 -> "ביטול"
        13 -> "טעינה"
        14 -> "רכישה"
        else -> "אירוע $type"
    }

    fun counterUse(use: Int): String = when (use) {
        2 -> "כרטיסיית נסיעות"
        3 -> "ערך צבור"
        else -> "חוזה תקופתי / הנחה"
    }

    fun profile(code: Int): String = when (code) {
        0, 1 -> "רגיל"
        else -> "פרופיל מס' $code"
    }
}
