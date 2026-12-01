package ru.ordercontrol.data

import java.time.ZoneId
import ru.ordercontrol.data.db.CallRecord
import ru.ordercontrol.data.db.CallRecordDao
import ru.ordercontrol.domain.AddressNormalizer
import ru.ordercontrol.domain.CloseReason
import ru.ordercontrol.domain.DeliveryDay
import ru.ordercontrol.domain.SheetOrderMatcher
import ru.ordercontrol.domain.SheetTarget

/** Сколько сделано и что делается прямо сейчас. */
data class SheetWriteProgress(
    val done: Int,
    val total: Int,
    val address: String,
)

/** Итог отправки в таблицу: что записано, что подтвердилось, что нет. */
data class SheetWriteOutcome(
    val total: Int,
    val written: Int,
    val confirmed: Int,
    val duplicates: Int,
    val skipped: Int,
    val notConfirmed: List<String>,
    val tabs: List<String>,
    val errors: List<String>,
)

/**
 * Комментарий для ячейки таблицы: текст оператора, а если включён
 * переключатель — телефон в формате `тел +7XXXXXXXXXX` после текста.
 */
internal fun buildSheetComment(record: CallRecord): String {
    val parts = mutableListOf<String>()
    record.comment.trim().takeIf { it.isNotEmpty() }?.let { parts.add(it) }
    val phone = record.phoneNormalized
    if (record.withPhoneInComment && phone != null) {
        parts.add("тел $phone")
    }
    return parts.joinToString(" ")
}

/**
 * Район для ячейки таблицы.
 *
 * Сначала район из самой записи: у ручных заказов его подставляет база
 * адресов или вводит оператор. У заказов по звонку района в записи нет —
 * тогда он ищется в базе адресов: по адресу доставки, затем по адресу из
 * поля ввода и по контакту. Названия у одного адреса бывают разными, поэтому
 * одного написания мало. Если не нашлось ничего, ячейка остаётся пустой.
 *
 * @param lookup поиск района по адресу.
 */
internal suspend fun resolveDistrict(
    record: CallRecord,
    lookup: suspend (String) -> String?,
): String {
    record.district?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val candidates = listOf(
        record.deliveryAddress,
        record.addressText,
        record.displayName.orEmpty(),
    )
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    for (address in candidates) {
        lookup(address)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    }
    return ""
}

/**
 * Заказ для таблицы: адрес, бутыли, комментарий и район.
 *
 * Район берётся из записи, а если его там нет — из базы адресов. Заказ,
 * принятый по телефону, попадает в таблицу с тем же набором полей, что и
 * ручной: адрес, количество и район.
 *
 * @param districtLookup поиск района по адресу, если в записи его нет.
 */
internal suspend fun CallRecord.toSheetOrder(
    districtLookup: suspend (String) -> String?,
): SheetWriteOrder = SheetWriteOrder(
    address = deliveryAddress.trim(),
    bottles = bottlesText.trim(),
    comment = buildSheetComment(this),
    district = resolveDistrict(this, districtLookup),
    otherDay = deliveryDay == DeliveryDay.OTHER_DAY,
)

/**
 * Запись необработанных заказов в Google Таблицу.
 *
 * Порядок: отбираем заказы → отбрасываем дубли (и те, что приложение уже
 * писало вчера или сегодня, и повторы внутри одной партии) → пишем пачками
 * по вкладкам → закрываем заказы по ответу скрипта: он возвращает адрес,
 * строку и колонку каждой записанной и каждой пропущенной строки, перечитывать
 * вкладки после записи не нужно. Обрыв сети в середине не отменяет
 * подтверждение уже записанного: иначе те же заказы ушли бы в таблицу второй
 * раз. Вторая линия защиты — скрипт: он не пишет пару «адрес + бутыли»,
 * которая уже стоит во вкладке, поэтому повтор после остановки дублей не
 * создаёт (скрипт версии 4).
 *
 * Первый запрос записи заодно несёт обмен общей историей (`operator` + `push`):
 * один POST вместо двух. Скрипт старой версии поля `history` в ответе не
 * вернёт — тогда, как и при пустой партии или ошибке записи, история
 * синхронизируется отдельным запросом.
 */
class SheetWriteRepository(
    private val callDao: CallRecordDao,
    private val client: SheetWriteClient,
    // В JVM-тестах базы адресов и истории нет: отправка подменяет швы ниже.
    private val addressBase: AddressBaseRepository? = null,
    private val history: HistorySyncRepository? = null,
    private val now: () -> Long = System::currentTimeMillis,
    /** Шов для тестов: запись вкладки без настоящей сети. */
    internal val writeTab: suspend (
        tab: String,
        orders: List<SheetWriteOrder>,
        operator: String?,
        push: List<HistoryPushItem>,
    ) -> SheetWriteResult = { tab, orders, operator, push ->
        client.write(tab, orders, operator, push)
    },
) {

    suspend fun send(onProgress: (SheetWriteProgress) -> Unit): SheetWriteOutcome {
        val records = callDao.openRecords()
        // Пропущенные звонки и «не клиент» в таблицу не идут: там только заказы.
        val eligible = records.filter { record ->
            !record.isSkipped && record.isAnswered != false && record.deliveryAddress.isNotBlank()
        }

        // Дубль не пишем: либо приложение уже записывало этот адрес вчера
        // или сегодня, либо он уже встречался выше в этой же партии.
        val writtenBefore = callDao.writtenAddressesSinceYesterday()
        val seen = mutableSetOf<String>()
        val pending = mutableListOf<CallRecord>()
        var duplicates = 0
        for (record in eligible) {
            val normalized = AddressNormalizer.normalize(record.deliveryAddress)
            if (normalized in writtenBefore ||
                (normalized.isNotEmpty() && !seen.add(normalized))
            ) {
                duplicates += 1
                continue
            }
            pending.add(record)
        }

        val outcome = MutableOutcome(
            total = eligible.size,
            duplicates = duplicates,
            skipped = records.size - eligible.size,
        )

        val exchange = history?.pendingExchange()
        val historyApplied = pending.isNotEmpty() && writeOrders(pending, exchange, outcome, onProgress)

        // История не обменялась в запросе записи — нечего было писать, старый
        // скрипт или ошибка записи. Отдельный запрос, как раньше; ошибка
        // обмена не должна заслонять итог записи.
        if (!historyApplied) {
            runCatching { history?.sync() }
        }

        return outcome.toResult()
    }

    /** @return удался ли обмен историей, вложенный в первый запрос записи. */
    private suspend fun writeOrders(
        pending: List<CallRecord>,
        exchange: HistoryExchange?,
        outcome: MutableOutcome,
        onProgress: (SheetWriteProgress) -> Unit,
    ): Boolean {
        val zone = ZoneId.systemDefault()
        val byTab = pending.groupBy { record ->
            SheetsClient.tabName(SheetTarget.date(record.incomingAt, record.deliveryDay, zone))
        }

        var done = 0
        var historyApplied = false

        for ((index, entry) in byTab.entries.withIndex()) {
            val tab = entry.key
            val records = entry.value
            // Обмен историей едет в первом запросе: повторять его в каждом —
            // лишняя работа, скрипт и так дедуплицирует по id.
            val carried = if (index == 0) exchange else null
            onProgress(SheetWriteProgress(done = done, total = pending.size, address = records.first().deliveryAddress))
            val result = writeTab(
                tab,
                records.map { record ->
                    record.toSheetOrder { address -> addressBase?.find(address)?.district }
                },
                carried?.operator,
                carried?.push ?: emptyList(),
            )
            done += records.size

            when (result) {
                is SheetWriteResult.Success -> {
                    outcome.tabs.add(tab)
                    outcome.written += result.written.size
                    // Скрипт сам пропустил пары «адрес + бутыли», которые уже
                    // стояли во вкладке (повторная отправка после обрыва):
                    // их тоже считаем дублями.
                    outcome.duplicates += result.duplicates.size
                    closeConfirmed(tab, records, result.written + result.duplicates, outcome)

                    if (carried != null && result.history != null) {
                        history?.apply(
                            carried,
                            HistorySyncResult.Success(rows = result.history, accepted = result.accepted),
                        )
                        historyApplied = true
                    }
                }

                is SheetWriteResult.TabMissing -> {
                    outcome.errors.add("вкладки ${result.tab} нет")
                }

                is SheetWriteResult.Failure -> {
                    outcome.errors.add("ошибка записи: ${result.reason}")
                }

                is SheetWriteResult.NoNetwork -> {
                    // Причину показываем оператору: «нет сети» одинаково
                    // выглядит и при обрыве, и при таймауте, и при блокировке.
                    outcome.errors.add(
                        result.reason?.let { "нет сети: $it" } ?: "нет сети",
                    )
                }
            }
        }

        onProgress(SheetWriteProgress(done = pending.size, total = pending.size, address = ""))
        return historyApplied
    }

    /**
     * Закрывает записи по ответу скрипта: адрес, строка и колонка каждой
     * строки известны из `written`/`duplicates`, вкладку перечитывать не
     * нужно — скрипт пишет сам и сам отчитывается о результате.
     */
    private suspend fun closeConfirmed(
        tab: String,
        records: List<CallRecord>,
        rows: List<SheetWrittenRow>,
        outcome: MutableOutcome,
    ) {
        val byAddress = rows.associateBy { AddressNormalizer.normalize(it.address) }
        for (record in records) {
            val row = byAddress[AddressNormalizer.normalize(record.deliveryAddress)]
            if (row == null) {
                outcome.notConfirmed.add(record.deliveryAddress)
                continue
            }
            val closed = callDao.closeWrittenBySheet(
                id = record.id,
                at = now(),
                reason = CloseReason.SHEET,
                // Ключ той же формы, что у проверки: иначе собственная
                // запись не блокирует свою строку при следующей сверке.
                sheetKey = SheetOrderMatcher.rowKey(tab, row.row, row.column),
            )
            if (closed > 0) {
                outcome.confirmed += 1
            }
        }
    }

    private class MutableOutcome(
        val total: Int,
        var duplicates: Int,
        val skipped: Int,
    ) {
        var written: Int = 0
        var confirmed: Int = 0
        val notConfirmed = mutableListOf<String>()
        val tabs = mutableListOf<String>()
        val errors = mutableListOf<String>()

        fun toResult(): SheetWriteOutcome = SheetWriteOutcome(
            total = total,
            written = written,
            confirmed = confirmed,
            duplicates = duplicates,
            skipped = skipped,
            notConfirmed = notConfirmed.toList(),
            tabs = tabs.toList(),
            errors = errors.toList(),
        )
    }
}
