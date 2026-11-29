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
                val recs = readAllRecords(sfi)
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

    private fun selectApplication(): ByteArray? {
        for (aid in CALYPSO_AIDS) {
            for (c in intArrayOf(0x00, 0x94)) {
                val r = send(byteArrayOf(c.toByte(), 0xA4.toByte(), 0x04, 0x00, aid.size.toByte()) + aid + 0x00)
                if (r.ok) { cla = c; return r.data }
            }
        }
        // כרטיסים ישנים (Calypso Rev1): בחירת DF 2000 לפי נתיב
        for (c in intArrayOf(0x94, 0x00)) {
            val r = send(byteArrayOf(c.toByte(), 0xA4.toByte(), 0x00, 0x00, 0x02, 0x20, 0x00))
            if (r.ok) { cla = c; return r.data }
        }
        return null
    }

    private fun readAllRecords(sfi: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        for (rec in 1..MAX_RECORDS) {
            val data = readRecord(sfi, rec) ?: break
            out += data
        }
        return out
    }

    private fun readRecord(sfi: Int, rec: Int): ByteArray? {
        val p2 = ((sfi shl 3) or 4).toByte()
        var r = send(byteArrayOf(cla.toByte(), 0xB2.toByte(), rec.toByte(), p2, 0x00))
        if (r.sw1 == 0x6C) { // אורך שגוי – הכרטיס מציין את האורך הנכון
            r = send(byteArrayOf(cla.toByte(), 0xB2.toByte(), rec.toByte(), p2, r.sw2.toByte()))
        }
        if (r.sw == 0x6E00 && cla == 0x00) { // CLA לא נתמך – מעבר ל-94
            cla = 0x94
            return readRecord(sfi, rec)
        }
        return if (r.ok) r.data else null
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
        if (log.size < 400) log += "> ${apdu.toHex()}\n< ${acc.toHex()} ${"%02X%02X".format(sw1, sw2)}"
        return Resp(acc, sw1, sw2)
    }

    companion object {
        const val MAX_RECORDS = 16

        /** "1TIC.ICA" – מזהה היישום של Calypso/Intercode שבו משתמש רב-קו */
        val CALYPSO_AIDS = listOf(
            "1TIC.ICA".toByteArray(Charsets.US_ASCII),
            "3MTR.ICA".toByteArray(Charsets.US_ASCII),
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
