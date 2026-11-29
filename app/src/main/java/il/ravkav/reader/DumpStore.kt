package il.ravkav.reader

import android.content.Context
import il.ravkav.reader.card.CardDump
import il.ravkav.reader.card.toHex
import org.json.JSONArray
import org.json.JSONObject

/** שמירת הקריאה האחרונה במכשיר בלבד (לא נשלח לשום מקום) */
object DumpStore {
    private const val PREFS = "ravkav"
    private const val KEY = "last_dump"

    fun save(ctx: Context, d: CardDump) {
        val files = JSONObject()
        d.files.forEach { (sfi, recs) -> files.put(sfi.toString(), JSONArray(recs.map { it.toHex() })) }
        val o = JSONObject()
            .put("uid", d.uid)
            .put("fci", d.fci?.toHex())
            .put("files", files)
            .put("partial", d.partial)
            .put("cla", d.cla)
            .put("at", d.readAtMillis)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, o.toString()).apply()
    }

    fun load(ctx: Context): CardDump? = runCatching {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
        val o = JSONObject(s)
        val filesJ = o.getJSONObject("files")
        val files = LinkedHashMap<Int, List<ByteArray>>()
        filesJ.keys().forEach { k ->
            val arr = filesJ.getJSONArray(k)
            files[k.toInt()] = (0 until arr.length()).map { hex(arr.getString(it)) }
        }
        CardDump(
            uid = o.optString("uid"),
            fci = o.optString("fci").takeIf { it.isNotEmpty() && it != "null" }?.let(::hex),
            files = files,
            partial = o.optBoolean("partial"),
            cla = o.optInt("cla"),
            readAtMillis = o.optLong("at"),
            apduLog = emptyList(),
        )
    }.getOrNull()

    fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
