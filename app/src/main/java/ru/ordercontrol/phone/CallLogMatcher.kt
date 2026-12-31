package ru.ordercontrol.phone

import ru.ordercontrol.domain.PhoneNormalizer

/** Минимальные данные записи о звонке для сопоставления с журналом. */
internal data class CallLogRecordRef(
    val recordId: Long,
    val phone: String?,
    val incomingAt: Long,
    val callLogId: Long?,
)

/**
 * Сопоставляет записи о звонках со строками системного журнала: одна строка
 * журнала достаётся не более чем одной записи.
 *
 * В журнале время отвеченного звонка — момент ответа, а в записи приложения —
 * начало звонка (гудки), поэтому строка журнала может быть позже записи.
 * Записи с известным номером разбираются раньше записей без номера: иначе
 * «скрытый» звонок следующего клиента мог бы забрать строку предыдущего.
 */
internal object CallLogMatcher {

    /** Насколько строка журнала может опережать начало звонка (сдвиг часов). */
    const val SKEW_MS = 5_000L

    /** Насколько позже начала звонка журнал может записать время (ответ). */
    const val LATE_MS = 90_000L

    /** id строк журнала, уже принадлежащих переданным записям. */
    fun claimedEntryIds(
        records: List<CallLogRecordRef>,
        entries: List<CallLogEntry>,
    ): Set<Long> = assign(records, entries).values.toSet()

    fun assign(
        records: List<CallLogRecordRef>,
        entries: List<CallLogEntry>,
    ): Map<Long, Long> {
        val taken = mutableSetOf<Long>()
        val result = mutableMapOf<Long, Long>()

        for (record in records) {
            val id = record.callLogId ?: continue
            result[record.recordId] = id
            taken += id
        }

        val knownPhone = records
            .filter { it.callLogId == null && it.phone != null }
            .sortedBy { it.incomingAt }
        for (record in knownPhone) {
            val entry = bestEntry(record, entries, taken) ?: continue
            result[record.recordId] = entry.id
            taken += entry.id
        }

        val hiddenPhone = records
            .filter { it.callLogId == null && it.phone == null }
            .sortedBy { it.incomingAt }
        for (record in hiddenPhone) {
            val entry = bestEntry(record, entries, taken) ?: continue
            result[record.recordId] = entry.id
            taken += entry.id
        }

        return result
    }

    fun bestEntry(
        record: CallLogRecordRef,
        entries: List<CallLogEntry>,
        taken: Set<Long>,
    ): CallLogEntry? {
        val from = record.incomingAt - SKEW_MS
        val to = record.incomingAt + LATE_MS
        return entries.asSequence()
            .filter { it.id !in taken && it.date in from..to }
            .filter { phoneCompatible(record.phone, PhoneNormalizer.normalize(it.number)) }
            .minByOrNull { kotlin.math.abs(it.date - record.incomingAt) }
    }

    /** Строка журнала без номера может принадлежать любому звонку. */
    fun phoneCompatible(recordPhone: String?, entryPhone: String?): Boolean =
        recordPhone == null || entryPhone == null || recordPhone == entryPhone
}
