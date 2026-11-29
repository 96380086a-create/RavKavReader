package il.ravkav.reader.card

import il.ravkav.reader.card.En1545Field.Bitmap
import il.ravkav.reader.card.En1545Field.Container
import il.ravkav.reader.card.En1545Field.Fixed
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/*
 * מבנה הרשומות לפי הפרויקט הפתוח Metrodroid ו-cardpeek (סקריפט c376n3),
 * בתוספת שדות הפרופיל של בעל הכרטיס.
 */

data class RavKavProfile(val code: Int, val validUntil: LocalDate?)

data class RavKavContract(
    val index: Int,
    val provider: Int,
    val tariff: Int,
    val counterUse: Int,
    val counter: Int?,
    val start: LocalDate?,
    val end: LocalDate?,
    val saleDate: LocalDate?,
    val saleDevice: Int,
    val saleNumber: Int,
    val interchange: Boolean,
    val restrictCode: Int?,
    val restrictDuration: Int?,
    val duration: Int?,
    val raw: ByteArray,
    val fields: Map<String, Long>,
) {
    /** ערך צבור – יתרה באגורות */
    val balanceAgorot: Int? get() = if (counterUse == 3) counter else null
    val tripsLeft: Int? get() = if (counterUse == 2) counter else null

    fun isActive(today: LocalDate): Boolean {
        if (start != null && start.isAfter(today)) return false
        if (end != null && end.isBefore(today)) return false
        if (counterUse == 2 && counter == 0) return false
        return true
    }
}

data class RavKavEvent(
    val time: ZonedDateTime?,
    val firstStamp: ZonedDateTime?,
    val provider: Int,
    val contractPointer: Int,
    val eventCode: Int,
    val transfer: Boolean,
    val location: Int?,
    val route: Int?,
    val stopEnRoute: Int?,
    val vehicle: Int?,
    val routeSystem: Int?,
    val fareCode: Int?,
    val priceAgorot: Int?,
    val special: Boolean,
    val raw: ByteArray,
    val fields: Map<String, Long>,
) {
    val transport: Int get() = eventCode shr 4
    val type: Int get() = eventCode and 0xF
    val displayRoute: Int?
        get() = route?.takeIf { it != 0 }?.let { if (provider == RavKavLookup.EGGED) it % 1000 else it }
}

data class RavKavCard(
    val serial: Long?,
    val networkId: Int,
    val isRavKav: Boolean,
    val envVersion: Int,
    val applicationNumber: Long,
    val issueDate: LocalDate?,
    val validUntil: LocalDate?,
    val payMethod: Int,
    val birthDate: LocalDate?,
    val holderId: Long,
    val holderCompany: Int,
    val holderCompanyId: Long,
    val profiles: List<RavKavProfile>,
    val chipSerial: String?,
    val manufactureDate: LocalDate?,
    val contracts: List<RavKavContract>,
    val events: List<RavKavEvent>,
    val dump: CardDump,
) {
    val isPersonal get() = holderId != 0L
    val totalBalanceAgorot: Int? get() = contracts.mapNotNull { it.balanceAgorot }.takeIf { it.isNotEmpty() }?.sum()
}

object RavKavParser {
    val ZONE: ZoneId = ZoneId.of("Asia/Jerusalem")
    private val EPOCH: LocalDate = LocalDate.of(1997, 1, 1)
    private val EPOCH_INSTANT: Instant = Instant.parse("1997-01-01T00:00:00Z")

    private const val NETWORK_A = 0x37602
    private const val NETWORK_B = 0x37603

    private val ENV_FIELDS = Container(
        Fixed("EnvVersion", 3),
        Fixed("EnvNetworkId", 20),          // 0x376 = ישראל + מנפיק
        Fixed("EnvApplicationNumber", 26),
        Fixed("EnvIssueDate", 14),
        Fixed("EnvEndDate", 14),
        Fixed("EnvPayMethod", 3),
        Fixed("HolderBirthDateBCD", 32),
        Fixed("HolderCompany", 14),
        Fixed("HolderCompanyId", 30),
        Fixed("HolderIdNumber", 30),
        Fixed("HolderProfile1Code", 6),
        Fixed("HolderProfile1Date", 14),
        Fixed("HolderProfile2Code", 6),
        Fixed("HolderProfile2Date", 14),
    )

    private val CONTRACT_FIELDS = Container(
        Fixed("ContractVersion", 3),
        Fixed("ContractStartDate", 14),
        Fixed("ContractProvider", 8),
        Fixed("ContractTariff", 11),
        Fixed("ContractSaleDate", 14),
        Fixed("ContractSaleDevice", 12),
        Fixed("ContractSaleNumber", 10),
        Fixed("ContractInterchange", 1),
        Bitmap(
            Fixed("ContractUnknownA", 5),
            Fixed("ContractRestrictCode", 5),
            Fixed("ContractRestrictDuration", 6),
            Fixed("ContractEndDate", 14),
            Fixed("ContractDuration", 8),
            Fixed("ContractUnknownB", 32),
            Fixed("ContractUnknownC", 6),
            Fixed("ContractUnknownD", 32),
            Fixed("ContractUnknownE", 32),
        ),
    )

    private val EVENT_FIELDS = Container(
        Fixed("EventVersion", 3),
        Fixed("EventServiceProvider", 8),
        Fixed("EventContractPointer", 4),
        Fixed("EventCode", 8),
        Fixed("EventDateTime", 30),
        Fixed("EventTransferFlag", 1),
        Fixed("EventFirstStampDateTime", 30),
        Fixed("EventContractPrefs", 32),
        Bitmap(
            Fixed("EventLocationId", 16),
            Fixed("EventRouteNumber", 16),
            Fixed("EventStopEnRoute", 8),
            Fixed("EventUnknownA", 12),
            Fixed("EventVehicleId", 14),
            Fixed("EventUnknownB", 4),
            Fixed("EventUnknownC", 8),
        ),
        Bitmap(
            Container(
                Fixed("EventRouteSystem", 10),
                Fixed("EventFareCode", 8),
                Fixed("EventPriceAmount", 16),
            ),
            Fixed("EventUnknownD", 32),
            Fixed("EventUnknownE", 32),
        ),
    )

    fun date(days: Int): LocalDate? = if (days == 0) null else EPOCH.plusDays(days.toLong())

    fun dateTime(seconds: Long): ZonedDateTime? =
        if (seconds == 0L) null else EPOCH_INSTANT.plusSeconds(seconds).atZone(ZONE)

    private fun bcd(v: Int): Int? {
        var result = 0
        var mult = 1
        var x = v
        if (x == 0) return 0
        while (x > 0) {
            val d = x and 0xF
            if (d > 9) return null
            result += d * mult
            mult *= 10
            x = x shr 4
        }
        return result
    }

    private fun bcdDate(v: Long): LocalDate? {
        if (v == 0L) return null
        val y = bcd((v shr 16).toInt() and 0xFFFF) ?: return null
        val m = bcd((v shr 8).toInt() and 0xFF) ?: return null
        val d = bcd(v.toInt() and 0xFF) ?: return null
        return runCatching { LocalDate.of(y, m, d) }.getOrNull()
    }

    /** מספר הכרטיס המודפס: בתגית BF0C/C7 בתשובת ה-SELECT, 4 הבתים האחרונים */
    fun serialFromFci(fci: ByteArray?): Long? {
        fci ?: return null
        val bf0c = Tlv.find(fci, "BF0C") ?: return null
        val c7 = Tlv.find(bf0c, "C7") ?: return null
        if (c7.size < 8) return null
        var v = 0L
        for (i in 4 until 8) v = (v shl 8) or (c7[i].toLong() and 0xFF)
        return v
    }

    fun parse(dump: CardDump): RavKavCard {
        val envRaw = dump.record(Sfi.ENVIRONMENT, 1) ?: ByteArray(29)
        val env = En1545Parser.parse(envRaw, ENV_FIELDS)
        val network = env.int("EnvNetworkId")

        val profiles = listOf(1, 2).mapNotNull { i ->
            val code = env.int("HolderProfile${i}Code")
            val d = date(env.int("HolderProfile${i}Date"))
            if (code == 0 && d == null) null else RavKavProfile(code, d)
        }

        // נתוני שבב (ICC): מספר סידורי של השבב ותאריך ייצור
        val icc = dump.record(Sfi.ICC, 1)
        val chipSerial = icc?.takeIf { it.size >= 20 }?.copyOfRange(12, 20)?.toHex()
        val manufacture = icc?.takeIf { it.size >= 27 }?.let {
            val days = ((it[25].toInt() and 0xFF) shl 8) or (it[26].toInt() and 0xFF)
            if (days == 0) null else LocalDate.of(1990, 1, 1).plusDays(days.toLong())
        }

        // מונים: קובץ 0x19 רשומה 1 – 3 בתים לכל חוזה
        val counters = dump.record(Sfi.COUNTERS, 1)
        fun counterFor(idx: Int): Int? {
            if (counters != null && counters.size >= idx * 3) {
                val o = (idx - 1) * 3
                return ((counters[o].toInt() and 0xFF) shl 16) or
                    ((counters[o + 1].toInt() and 0xFF) shl 8) or (counters[o + 2].toInt() and 0xFF)
            }
            if (idx in 1..4) { // קבצי מונה נפרדים (0x0A..0x0D)
                val own = dump.record(0x09 + idx, 1) ?: return null
                if (own.size < 3) return null
                return ((own[0].toInt() and 0xFF) shl 16) or ((own[1].toInt() and 0xFF) shl 8) or (own[2].toInt() and 0xFF)
            }
            return null
        }

        val contractRecords = dump.records(Sfi.CONTRACTS) + dump.records(Sfi.CONTRACTS_2)
        val contracts = contractRecords.mapIndexedNotNull { i, raw ->
            if (raw.isAllZero()) return@mapIndexedNotNull null
            val p = En1545Parser.parse(raw, CONTRACT_FIELDS)
            val tariff = p.int("ContractTariff")
            RavKavContract(
                index = i + 1,
                provider = p.int("ContractProvider"),
                tariff = tariff,
                counterUse = (tariff shr 6) and 0x7,
                counter = counterFor(i + 1),
                start = date(p.int("ContractStartDate")),
                end = if (p.has("ContractEndDate")) date(p.int("ContractEndDate")) else null,
                saleDate = date(p.int("ContractSaleDate")),
                saleDevice = p.int("ContractSaleDevice"),
                saleNumber = p.int("ContractSaleNumber"),
                interchange = p.int("ContractInterchange") == 1,
                restrictCode = p["ContractRestrictCode"]?.toInt(),
                restrictDuration = p["ContractRestrictDuration"]?.toInt(),
                duration = p["ContractDuration"]?.toInt(),
                raw = raw,
                fields = p.entries(),
            )
        }

        fun parseEvents(sfi: Int, special: Boolean) = dump.records(sfi).mapNotNull { raw ->
            if (raw.isAllZero()) return@mapNotNull null
            val p = En1545Parser.parse(raw, EVENT_FIELDS)
            RavKavEvent(
                time = dateTime(p["EventDateTime"] ?: 0),
                firstStamp = dateTime(p["EventFirstStampDateTime"] ?: 0),
                provider = p.int("EventServiceProvider"),
                contractPointer = p.int("EventContractPointer"),
                eventCode = p.int("EventCode"),
                transfer = p.int("EventTransferFlag") == 1,
                location = p["EventLocationId"]?.toInt(),
                route = p["EventRouteNumber"]?.toInt(),
                stopEnRoute = p["EventStopEnRoute"]?.toInt(),
                vehicle = p["EventVehicleId"]?.toInt(),
                routeSystem = p["EventRouteSystem"]?.toInt(),
                fareCode = p["EventFareCode"]?.toInt(),
                priceAgorot = p["EventPriceAmount"]?.toInt(),
                special = special,
                raw = raw,
                fields = p.entries(),
            )
        }

        val events = (parseEvents(Sfi.EVENTS, false) + parseEvents(Sfi.SPECIAL_EVENTS, true))
            .distinctBy { it.raw.toHex() }
            .sortedByDescending { it.time?.toEpochSecond() ?: Long.MIN_VALUE }

        return RavKavCard(
            serial = serialFromFci(dump.fci),
            networkId = network,
            isRavKav = network == NETWORK_A || network == NETWORK_B,
            envVersion = env.int("EnvVersion"),
            applicationNumber = env["EnvApplicationNumber"] ?: 0,
            issueDate = date(env.int("EnvIssueDate")),
            validUntil = date(env.int("EnvEndDate")),
            payMethod = env.int("EnvPayMethod"),
            birthDate = bcdDate(env["HolderBirthDateBCD"] ?: 0),
            holderId = env["HolderIdNumber"] ?: 0,
            holderCompany = env.int("HolderCompany"),
            holderCompanyId = env["HolderCompanyId"] ?: 0,
            profiles = profiles,
            chipSerial = chipSerial,
            manufactureDate = manufacture,
            contracts = contracts,
            events = events,
            dump = dump,
        )
    }
}

/** חיפוש פשוט בתגיות BER-TLV */
object Tlv {
    fun find(data: ByteArray, tagHex: String): ByteArray? {
        var i = 0
        while (i < data.size) {
            val tagStart = i
            if (data[i] == 0x00.toByte() || data[i] == 0xFF.toByte()) { i++; continue }
            val first = data[i++].toInt() and 0xFF
            if (first and 0x1F == 0x1F) {
                while (i < data.size && (data[i].toInt() and 0x80) != 0) i++
                i++
            }
            if (i > data.size) return null
            val tag = data.copyOfRange(tagStart, i).toHex()
            if (i >= data.size) return null
            var len = data[i++].toInt() and 0xFF
            if (len and 0x80 != 0) {
                val n = len and 0x7F
                len = 0
                repeat(n) { if (i < data.size) len = (len shl 8) or (data[i++].toInt() and 0xFF) }
            }
            if (i + len > data.size) return null
            val value = data.copyOfRange(i, i + len)
            if (tag.equals(tagHex, ignoreCase = true)) return value
            val constructed = (first and 0x20) != 0
            if (constructed) find(value, tagHex)?.let { return it }
            i += len
        }
        return null
    }
}
