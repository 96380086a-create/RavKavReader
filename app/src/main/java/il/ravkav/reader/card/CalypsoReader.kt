package il.ravkav.reader.card

import java.io.IOException

/** ממשק תקשורת מופשט – מאפשר לבדוק את הקוד גם בלי כרטיס אמיתי */
fun interface Transceiver {
    @Throws(IOException::class)
    fun transceive(apdu: ByteArray): ByteArray
}

/** תוצאת קריאה גולמית של הכרטיס */
class CardDump(
    val uid: String,
    val fci: ByteArray?,
    /** SFI -> רשימת רשומות (רשומה 1 במקום 0) */
    val files: Map<Int, List<ByteArray>>,
    val partial: Boolean,
    val cla: Int,
    val readAtMillis: Long,
    val apduLog: List<String>,
) {
    fun record(sfi: Int, num: Int): ByteArray? = files[sfi]?.getOrNull(num - 1)
    fun records(sfi: Int): List<ByteArray> = files[sfi].orEmpty()
}

class NotCalypsoException : Exception("הכרטיס אינו כרטיס Calypso / רב-קו")

/**
 * קורא את כל הקבצים הציבוריים בכרטיס Calypso (רב-קו).
 * הקריאה לא דורשת מפתחות: קובצי הסביבה, החוזים, המונים והאירועים פתוחים לקריאה.
 */
class CalypsoReader(private val io: Transceiver, private val uid: String) {

    private val log = ArrayList<String>()
    private var cla = 0x00

    fun read(onProgress: (Int, Int) -> Unit = { _, _ -> }): CardDump {
        val fci = selectApplication() ?: throw NotCalypsoException()

        val files = LinkedHashMap<Int, List<ByteArray>>()
        var partial = false
        val order = PRIORITY_SFIS + (1..30).filter { it !in PRIORITY_SFIS }
        try {
            order.forEachIndexed { i, sfi ->
                onProgress(i, order.size)
                sensitive = sfi == Sfi.ENVIRONMENT
                var recs = readAllBySfi(sfi)
                // אם הקריאה לפי SFI נכשלה – בחירת הקובץ לפי מזהה (כמו cardpeek)
                if (recs.isEmpty()) FID_BY_SFI[sfi]?.let { fid -> recs = readAllByFid(fid) }
                sensitive = false
                if (recs.isNotEmpty()) files[sfi] = recs
            }
        } catch (e: IOException) {
            // הכרטיס הורחק באמצע – נשמור מה שנקרא עד כה
            if (files.isEmpty()) throw e
            partial = true
        }
        onProgress(order.size, order.size)
        return CardDump(uid, fci, files, partial, cla, System.currentTimeMillis(), log.toList())
    }

    private var sensitive = false
    private var appSelectApdu: ByteArray? = null

    private fun selectApplication(): ByteArray? {
        for (aid in CALYPSO_AIDS) {
            for (c in intArrayOf(0x00, 0x94)) {
                val apdu = byteArrayOf(c.toByte(), 0xA4.toByte(), 0x04, 0x00, aid.size.toByte()) + aid + 0x00
                val r = send(apdu)
                if (r.ok) { cla = c; appSelectApdu = apdu; return r.data }
            }
        }
        // כרטיסים ישנים (Calypso Rev1): בחירת DF 2000 לפי נתיב
        for (c in intArrayOf(0x94, 0x00)) {
            val apdu = byteArrayOf(c.toByte(), 0xA4.toByte(), 0x00, 0x00, 0x02, 0x20, 0x00)
            val r = send(apdu)
            if (r.ok) { cla = c; appSelectApdu = apdu; return r.data }
        }
        return null
    }

    private fun readAllBySfi(sfi: Int): List<ByteArray> = readLoop(((sfi shl 3) or 4))

    /** בחירת קובץ לפי מזהה (FID) בכמה צורות, ואז קריאת רשומות מהקובץ הנוכחי (P2=04) */
    private fun readAllByFid(fid: Int): List<ByteArray> {
        val hi = (fid shr 8).toByte()
        val lo = (fid and 0xFF).toByte()
        val variants = listOf(
            byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x00, 0x02, hi, lo, 0x00),
            byteArrayOf(0x00, 0xA4.toByte(), 0x02, 0x04, 0x02, hi, lo, 0x00),
            byteArrayOf(0x00, 0xA4.toByte(), 0x09, 0x00, 0x02, hi, lo, 0x00),
            byteArrayOf(0x00, 0xA4.toByte(), 0x08, 0x00, 0x04, 0x20, 0x00, hi, lo, 0x00),
            byteArrayOf(0x94.toByte(), 0xA4.toByte(), 0x00, 0x00, 0x02, hi, lo),
            byteArrayOf(0x94.toByte(), 0xA4.toByte(), 0x08, 0x00, 0x04, 0x20, 0x00, hi, lo),
        )
        for (v in variants) {
            val r = send(v)
            if (r.ok || r.sw1 == 0x61) {
                val savedCla = cla
                cla = v[0].toInt() and 0xFF
                val recs = readLoop(0x04, recordSizeFromFci(r.data))
                if (recs.isEmpty()) cla = savedCla
                reselectApp()
                if (recs.isNotEmpty()) return recs
            }
        }
        return emptyList()
    }

    private fun reselectApp() { appSelectApdu?.let { send(it) } }

    /** גודל רשומה מתוך תשובת ה-SELECT (תגית 85, הבית השלישי) – כמו ב-cardpeek */
    private fun recordSizeFromFci(fci: ByteArray): Int? {
        val t85 = Tlv.find(fci, "85") ?: return null
        return if (t85.size >= 3) (t85[2].toInt() and 0xFF).takeIf { it in 1..250 } else null
    }

    private fun readLoop(p2: Int, size: Int? = null): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        for (rec in 1..MAX_RECORDS) {
            val data = readRecord(p2, rec, size) ?: break
            out += data
        }
        return out
    }

    /** קריאת רשומה: אורך 29 (0x1D) מפורש, אחר כך אורך פתוח, ובשני ה-CLA */
    private fun readRecord(p2: Int, rec: Int, size: Int?): ByteArray? {
        val lengths = listOfNotNull(size, 0x1D, 0x00).distinct()
        val classes = listOf(cla, if (cla == 0x00) 0x94 else 0x00)
        for (c in classes) {
            for (le in lengths) {
                var r = send(byteArrayOf(c.toByte(), 0xB2.toByte(), rec.toByte(), p2.toByte(), le.toByte()))
                if (r.sw1 == 0x6C) r = send(byteArrayOf(c.toByte(), 0xB2.toByte(), rec.toByte(), p2.toByte(), r.sw2.toByte()))
                if (r.ok && r.data.isNotEmpty()) { cla = c; return r.data }
                // הרשומה/הקובץ לא קיימים – אין טעם לנסות צורות אחרות
                if (r.sw == 0x6A83 || r.sw == 0x6A82) return null
            }
        }
        return null
    }

    private class Resp(val data: ByteArray, val sw1: Int, val sw2: Int) {
        val sw get() = (sw1 shl 8) or sw2
        val ok get() = sw == 0x9000
    }

    private fun send(apdu: ByteArray): Resp {
        var raw = io.transceive(apdu)
        if (raw.size < 2) throw IOException("תשובה קצרה מהכרטיס")
        var acc = raw.copyOfRange(0, raw.size - 2)
        var sw1 = raw[raw.size - 2].toInt() and 0xFF
        var sw2 = raw[raw.size - 1].toInt() and 0xFF
        var guard = 0
        while (sw1 == 0x61 && guard++ < 8) { // יש עוד נתונים – GET RESPONSE
            raw = io.transceive(byteArrayOf(cla.toByte(), 0xC0.toByte(), 0x00, 0x00, sw2.toByte()))
            if (raw.size < 2) break
            acc += raw.copyOfRange(0, raw.size - 2)
            sw1 = raw[raw.size - 2].toInt() and 0xFF
            sw2 = raw[raw.size - 1].toInt() and 0xFF
        }
        if (log.size < 1500) {
            // רשומות קובץ הסביבה (ת"ז, תאריך לידה) מסומנות כרגישות ומושמטות בשיתוף
            val mark = if (sensitive && acc.isNotEmpty()) "§" else ""
            log += "$mark> ${apdu.toHex()}  < ${acc.toHex()} ${"%02X%02X".format(sw1, sw2)}"
        }
        return Resp(acc, sw1, sw2)
    }

    companion object {
        const val MAX_RECORDS = 16

        /** "1TIC.ICA" – מזהה היישום של Calypso/Intercode שבו משתמש רב-קו */
        val CALYPSO_AIDS = listOf(
            "1TIC.ICA".toByteArray(Charsets.US_ASCII),
            "3MTR.ICA".toByteArray(Charsets.US_ASCII),
        )

        /** מזהי הקבצים (LID) של רב-קו לפי cardpeek */
        val FID_BY_SFI = mapOf(
            Sfi.ENVIRONMENT to 0x2001, Sfi.EVENTS to 0x2010, Sfi.CONTRACTS to 0x2020,
            Sfi.CONTRACTS_2 to 0x2030, Sfi.SPECIAL_EVENTS to 0x2040, Sfi.CONTRACT_LIST to 0x2050,
            Sfi.COUNTERS to 0x2069,
        )

        // הקבצים החשובים נקראים ראשונים, כדי שגם בקריאה חלקית יהיה מידע שימושי
        val PRIORITY_SFIS = listOf(
            Sfi.ENVIRONMENT, Sfi.CONTRACTS, Sfi.COUNTERS, Sfi.EVENTS,
            Sfi.SPECIAL_EVENTS, Sfi.CONTRACT_LIST, Sfi.CONTRACTS_2, Sfi.ICC, Sfi.ID,
        )
    }
}

object Sfi {
    const val ICC = 0x02
    const val ID = 0x03
    const val CONTRACTS_2 = 0x06
    const val ENVIRONMENT = 0x07
    const val EVENTS = 0x08
    const val CONTRACTS = 0x09
    const val COUNTERS = 0x19
    const val SPECIAL_EVENTS = 0x1D
    const val CONTRACT_LIST = 0x1E

    fun name(sfi: Int) = when (sfi) {
        ICC -> "ICC – נתוני שבב"
        ID -> "ID"
        0x04 -> "AID"
        0x05 -> "Display"
        CONTRACTS_2 -> "חוזים 2"
        ENVIRONMENT -> "סביבה ובעלים"
        EVENTS -> "יומן אירועים"
        CONTRACTS -> "חוזים"
        0x0A, 0x0B, 0x0C, 0x0D -> "מונה ${sfi - 9}"
        0x10 -> "מונים 2"
        COUNTERS -> "מונים"
        SPECIAL_EVENTS -> "אירועים מיוחדים"
        CONTRACT_LIST -> "רשימת חוזים"
        else -> "קובץ"
    }
}

fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it) }
fun ByteArray.isAllZero() = all { it == 0.toByte() }
