package il.ravkav.reader.card

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** כותב ביטים – לבניית רשומות בדיקה סינתטיות */
class BitWriter(sizeBytes: Int = 29) {
    val data = ByteArray(sizeBytes)
    var pos = 0
    fun put(value: Long, bits: Int): BitWriter {
        for (i in bits - 1 downTo 0) {
            if ((value shr i) and 1L == 1L) data[pos / 8] = (data[pos / 8].toInt() or (1 shl (7 - pos % 8))).toByte()
            pos++
        }
        return this
    }
}

class RavKavParserTest {
    private fun days(d: LocalDate) = (d.toEpochDay() - LocalDate.of(1997, 1, 1).toEpochDay())

    private fun fakeCard(): CardDump {
        val env = BitWriter()
            .put(1, 3).put(0x37602, 20).put(123456, 26)
            .put(days(LocalDate.of(2020, 5, 1)), 14).put(days(LocalDate.of(2030, 4, 30)), 14)
            .put(0, 3).put(0x19900215, 32).put(0, 14).put(0, 30).put(123456782, 30)
            .put(0, 6).put(0, 14).put(0, 6).put(0, 14)

        // חוזה ערך צבור: tariff עם counterUse=3 (ביטים 6-8)
        val contract = BitWriter()
            .put(1, 3).put(days(LocalDate.of(2024, 1, 1)), 14).put(3, 8).put((3 shl 6).toLong() or 5, 11)
            .put(days(LocalDate.of(2024, 1, 1)), 14).put(100, 12).put(7, 10).put(0, 1)
            .put(0b000001000, 9).put(days(LocalDate.of(2035, 1, 1)), 14) // רק ContractEndDate

        val counters = ByteArray(29).also { it[0] = 0; it[1] = 0x13; it[2] = 0x88.toByte() } // 5000 אגורות

        // אירוע: אגד, אוטובוס תיקוף (0x11), קו 1480, מחיר 550
        val evTime = 900_000_000L
        val event = BitWriter()
            .put(1, 3).put(3, 8).put(1, 4).put(0x11, 8).put(evTime, 30).put(0, 1).put(evTime, 30).put(0, 32)
            .put(0b0000011, 7).put(12345, 16).put(1480, 16)
            .put(0b001, 3).put(1, 10).put(2, 8).put(550, 16)

        val fci = byteArrayOf(
            0x6F, 0x19, 0x84.toByte(), 0x08) + "1TIC.ICA".toByteArray() + byteArrayOf(
            0xA5.toByte(), 0x0D, 0xBF.toByte(), 0x0C, 0x0A, 0xC7.toByte(), 0x08,
            0, 0, 0, 0, 0x01, 0x2A, 0x05, 0xF2.toByte(),
        )

        return CardDump(
            uid = "01020304", fci = fci,
            files = mapOf(
                Sfi.ENVIRONMENT to listOf(env.data),
                Sfi.CONTRACTS to listOf(contract.data, ByteArray(29)),
                Sfi.COUNTERS to listOf(counters),
                Sfi.EVENTS to listOf(event.data, ByteArray(29)),
            ),
            partial = false, cla = 0, readAtMillis = 0, apduLog = emptyList(),
        )
    }

    @Test fun parsesEnvironment() {
        val c = RavKavParser.parse(fakeCard())
        assertTrue(c.isRavKav)
        assertTrue(c.isPersonal)
        assertEquals(123456782L, c.holderId)
        assertEquals(LocalDate.of(1990, 2, 15), c.birthDate)
        assertEquals(LocalDate.of(2030, 4, 30), c.validUntil)
        assertEquals(0x012A05F2L, c.serial)
    }

    @Test fun parsesContractAndBalance() {
        val c = RavKavParser.parse(fakeCard())
        assertEquals(1, c.contracts.size)
        val k = c.contracts[0]
        assertEquals(3, k.counterUse)
        assertEquals(5000, k.balanceAgorot)
        assertEquals(LocalDate.of(2035, 1, 1), k.end)
        assertEquals(5000, c.totalBalanceAgorot)
    }

    @Test fun parsesEvent() {
        val c = RavKavParser.parse(fakeCard())
        assertEquals(1, c.events.size)
        val e = c.events[0]
        assertEquals(1, e.transport)
        assertEquals(1, e.type)
        assertEquals(480, e.displayRoute) // אגד: מודולו 1000
        assertEquals(12345, e.location)
        assertEquals(550, e.priceAgorot)
        assertNotNull(e.time)
    }

    @Test fun readerReadsRecordsUntilNotFound() {
        val record = ByteArray(29) { it.toByte() }
        val reader = CalypsoReader({ apdu ->
            when (apdu[1]) {
                0xA4.toByte() -> byteArrayOf(0x6F, 0x00, 0x90.toByte(), 0x00)
                0xB2.toByte() -> if (apdu[3].toInt() == ((Sfi.CONTRACTS shl 3) or 4) && apdu[2] <= 2)
                    record + byteArrayOf(0x90.toByte(), 0x00) else byteArrayOf(0x6A, 0x83.toByte())
                else -> byteArrayOf(0x6D, 0x00)
            }
        }, "00")
        val dump = reader.read()
        assertEquals(2, dump.records(Sfi.CONTRACTS).size)
        assertEquals(1, dump.files.size)
    }

    @Test fun readerFallsBackToFileIdSelection() {
        val record = ByteArray(29) { (it + 1).toByte() }
        var selected = 0
        val ok = byteArrayOf(0x90.toByte(), 0x00)
        val reader = CalypsoReader({ apdu ->
            when {
                apdu[1] == 0xA4.toByte() && apdu[2] == 0x04.toByte() -> { selected = 0; byteArrayOf(0x6F, 0x00) + ok }
                apdu[1] == 0xA4.toByte() && apdu[2] == 0x00.toByte() && apdu[0] == 0x00.toByte() && apdu.size >= 7 -> {
                    selected = ((apdu[5].toInt() and 0xFF) shl 8) or (apdu[6].toInt() and 0xFF); ok
                }
                apdu[1] == 0xA4.toByte() -> byteArrayOf(0x6A, 0x82.toByte())
                apdu[1] == 0xB2.toByte() && apdu[3] == 0x04.toByte() ->
                    if (selected == 0x2020 && apdu[2] <= 3) {
                        if (apdu[4] == 0x1D.toByte()) record + ok else byteArrayOf(0x67, 0x00)
                    } else byteArrayOf(0x6A, 0x83.toByte())
                apdu[1] == 0xB2.toByte() -> byteArrayOf(0x69, 0x81.toByte()) // SFI לא נתמך
                else -> byteArrayOf(0x6D, 0x00)
            }
        }, "00")
        val dump = reader.read()
        assertEquals(3, dump.records(Sfi.CONTRACTS).size)
        assertEquals(record.toHex(), dump.records(Sfi.CONTRACTS)[0].toHex())
    }
}
