package il.ravkav.reader.card

/**
 * מפענח מינימלי לפורמט EN1545 (התקן שעליו בנויות רשומות כרטיסי Calypso, כולל רב-קו).
 * הביטים נקראים משמאל לימין (MSB first).
 */
class BitReader(private val data: ByteArray) {
    val totalBits: Int get() = data.size * 8

    fun bits(offset: Int, length: Int): Long {
        require(length in 0..63) { "length out of range: $length" }
        if (offset < 0 || offset + length > totalBits) throw IndexOutOfBoundsException(
            "bits $offset+$length > $totalBits"
        )
        var v = 0L
        for (i in 0 until length) {
            val bitPos = offset + i
            val b = (data[bitPos / 8].toInt() shr (7 - bitPos % 8)) and 1
            v = (v shl 1) or b.toLong()
        }
        return v
    }
}

sealed class En1545Field {
    /** מספר שלם באורך קבוע */
    data class Fixed(val name: String, val bits: Int) : En1545Field()

    /** רצף שדות */
    class Container(vararg val fields: En1545Field) : En1545Field()

    /** מפת ביטים: קודם N ביטים (N = מספר תתי-השדות), ביט i (מה-LSB) מסמן אם תת-שדה i קיים */
    class Bitmap(vararg val fields: En1545Field) : En1545Field()
}

class En1545Parsed {
    private val values = LinkedHashMap<String, Long>()

    operator fun get(name: String): Long? = values[name]
    fun int(name: String): Int = (values[name] ?: 0L).toInt()
    fun has(name: String) = values.containsKey(name)
    internal fun put(name: String, v: Long) { values[name] = v }
    fun entries(): Map<String, Long> = values
}

object En1545Parser {
    fun parse(data: ByteArray, field: En1545Field): En1545Parsed {
        val out = En1545Parsed()
        try {
            parseField(BitReader(data), 0, field, out)
        } catch (_: IndexOutOfBoundsException) {
            // רשומה קצרה מהצפוי – מחזירים את מה שהצלחנו לפענח
        }
        return out
    }

    private fun parseField(r: BitReader, offset: Int, f: En1545Field, out: En1545Parsed): Int =
        when (f) {
            is En1545Field.Fixed -> {
                out.put(f.name, r.bits(offset, f.bits))
                offset + f.bits
            }
            is En1545Field.Container -> {
                var off = offset
                for (sub in f.fields) off = parseField(r, off, sub, out)
                off
            }
            is En1545Field.Bitmap -> {
                val n = f.fields.size
                val mask = r.bits(offset, n)
                var off = offset + n
                for (i in 0 until n) {
                    if ((mask shr i) and 1L == 1L) off = parseField(r, off, f.fields[i], out)
                }
                off
            }
        }
}
