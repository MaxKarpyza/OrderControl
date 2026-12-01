package ru.ordercontrol.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.ordercontrol.data.db.CallRecord
import ru.ordercontrol.data.db.CallRecordDao
import ru.ordercontrol.data.db.SharedHistoryDao
import ru.ordercontrol.data.db.SharedHistoryEntry
import ru.ordercontrol.domain.CloseReason

/** Что получилось из обмена общей историей. */
data class HistorySyncOutcome(
    /** Сколько своих записей таблица приняла. */
    val pushed: Int,
    /** Сколько чужих записей пришло. */
    val received: Int,
    /** Причина ошибки; `null` — всё прошло. */
    val error: String? = null,
    /** На развёртывании скрипт без общей истории. */
    val outdatedScript: Boolean = false,
)

/**
 * Подготовленный обмен историей, который можно вложить в другой запрос —
 * например, в запись заказов: приложение шлёт один POST вместо двух.
 */
data class HistoryExchange(
    /** Подпись оператора для вкладки `history`. */
    val operator: String,
    /** Свои записи, которые ещё не уходили в общую историю. */
    val push: List<HistoryPushItem>,
    /** Идентификатор оператора: по префиксу свои строки отличают от чужих. */
    internal val operatorId: String,
    /** Отправленные записи по их id в запросе — для отметки отправленными. */
    internal val recordIds: Map<String, Long>,
)

/**
 * Синхронизация истории обработанных заказов между операторами.
 *
 * Своя история остаётся в [CallRecord]: сюда попадают только чужие строки.
 * Один обмен отправляет новые свои записи, забирает чужие и заодно даёт
 * скрипту повод удалить строки старше срока хранения.
 *
 * Срок хранения продублирован здесь и в скрипте: записи старше него слать
 * бессмысленно — во вкладке их уже нет.
 */
class HistorySyncRepository(
    private val callDao: CallRecordDao,
    private val sharedDao: SharedHistoryDao,
    private val client: HistorySyncer,
    private val operators: OperatorProvider,
    private val now: () -> Long = System::currentTimeMillis,
) {

    /** Два обмена одновременно не нужны: они сделали бы то же самое. */
    private val mutex = Mutex()

    suspend fun sync(): HistorySyncOutcome = mutex.withLock {
        val syncedAt = now()
        val exchange = pendingExchange()
        applyLocked(exchange, client.sync(operator = exchange.operator, push = exchange.push))
    }

    /**
     * Выгрузка своей истории: отправляет в общую вкладку адреса, которые
     * ещё туда не уходили, и ничего не забирает.
     *
     * Отличие от [sync] — только в направлении: чужие записи не
     * запрашиваются и не показываются, поэтому локальная копия общей истории
     * остаётся прежней. Ручные заказы без телефона не выгружаются: скрипт
     * такие строки отбрасывает.
     */
    suspend fun export(): HistorySyncOutcome = mutex.withLock {
        val exportedAt = now()
        val exchange = pendingExchange()

        // Нечего выгружать — не тревожим сеть.
        if (exchange.push.isEmpty()) return@withLock HistorySyncOutcome(pushed = 0, received = 0)

        when (val result = client.sync(operator = exchange.operator, push = exchange.push)) {
            is HistorySyncResult.Success ->
                HistorySyncOutcome(
                    pushed = acknowledge(exchange.recordIds, result.accepted, exportedAt),
                    received = 0,
                )

            HistorySyncResult.Unsupported -> HistorySyncOutcome(
                pushed = 0,
                received = 0,
                outdatedScript = true,
            )

            HistorySyncResult.NoNetwork -> HistorySyncOutcome(
                pushed = 0,
                received = 0,
                error = "нет сети",
            )

            is HistorySyncResult.Failure -> HistorySyncOutcome(
                pushed = 0,
                received = 0,
                error = result.reason,
            )
        }
    }

    /**
     * Обмен, готовый к вложению в запрос записи заказов: приложение шлёт
     * один POST вместо двух. Сам по себе ничего не меняет — применить ответ
     * надо через [apply].
     */
    suspend fun pendingExchange(): HistoryExchange {
        val operator = operators.operator()
        val since = now() - RETENTION_MS
        val pending = callDao.unsentToHistory(reasons = CloseReason.HISTORY_REASONS, since = since)
        val records = pending.associateBy { record ->
            pushId(operator.id, record.id, record.processedAt ?: record.incomingAt)
        }
        return HistoryExchange(
            operator = operator.displayName,
            // Большой завал отправляем частями: запрос записи не должен
            // раздуваться до сотен строк и отваливаться по таймауту.
            push = records.entries.take(MAX_PUSH_ITEMS).map { (id, record) -> record.toPushItem(id) },
            operatorId = operator.id,
            recordIds = records.entries.take(MAX_PUSH_ITEMS).associate { (id, record) -> id to record.id },
        )
    }

    /**
     * Применяет результат обмена, привезённого ответом на другой запрос
     * (запись заказов): чужие строки — в локальную копию, свои — отмечаются
     * отправленными по [HistorySyncResult.Success.accepted].
     */
    suspend fun apply(exchange: HistoryExchange, result: HistorySyncResult): HistorySyncOutcome =
        mutex.withLock { applyLocked(exchange, result) }

    /** Без замка: [sync] уже под ним, а [apply] берёт его сам. */
    private suspend fun applyLocked(
        exchange: HistoryExchange,
        result: HistorySyncResult,
    ): HistorySyncOutcome {
        val syncedAt = now()

        return when (result) {
            is HistorySyncResult.Success -> {
                // Таблица подтвердила: эти строки больше не нужно отправлять.
                val pushed = acknowledge(exchange.recordIds, result.accepted, syncedAt)

                // Свои строки из таблицы не показываем: по ним есть своя история.
                val others = result.rows.filterNot { it.id.startsWith("${exchange.operatorId}:") }
                sharedDao.replaceAll(others.map { it.toEntry(syncedAt) })

                HistorySyncOutcome(pushed = pushed, received = others.size)
            }

            HistorySyncResult.Unsupported -> HistorySyncOutcome(
                pushed = 0,
                received = 0,
                outdatedScript = true,
            )

            HistorySyncResult.NoNetwork -> HistorySyncOutcome(
                pushed = 0,
                received = 0,
                error = "нет сети",
            )

            is HistorySyncResult.Failure -> HistorySyncOutcome(
                pushed = 0,
                received = 0,
                error = result.reason,
            )
        }
    }

    /** @return сколько записей таблица подтвердила и которые теперь отмечены отправленными. */
    private suspend fun acknowledge(
        byPushedId: Map<String, Long>,
        accepted: Set<String>,
        at: Long,
    ): Int {
        val ids = accepted.mapNotNull { byPushedId[it] }
        if (ids.isNotEmpty()) {
            // Отметка одна на всю пачку: время обмена, а не каждой записи.
            callDao.markHistorySent(ids = ids, at = at)
        }
        return ids.size
    }

    companion object {
        /** Срок хранения строки во вкладке `history`; столько же в скрипте. */
        const val RETENTION_DAYS = 2

        /** Сколько своих записей уходит в одном запросе; остальное — следующими. */
        private const val MAX_PUSH_ITEMS = 200

        val RETENTION_MS: Long = RETENTION_DAYS * 24 * 60 * 60 * 1000L

        /**
         * Идентификатор строки в таблице.
         *
         * Начинается с идентификатора оператора: по этому префиксу свои
         * строки отличаются от чужих, даже если оператор потом ввёл ФИО.
         * Время в ключе нужно на случай, если номер записи в базе повторно
         * используется после очистки.
         */
        internal fun pushId(operatorId: String, recordId: Long, processedAt: Long): String =
            "$operatorId:$recordId:$processedAt"
    }
}

private fun CallRecord.toPushItem(id: String): HistoryPushItem = HistoryPushItem(
    id = id,
    // Запрос не берёт записи без номера, но на всякий случай.
    phone = phoneNormalized.orEmpty(),
    address = deliveryAddress.trim(),
    district = district?.trim()?.takeIf { it.isNotEmpty() },
    bottles = bottlesText.trim(),
    comment = comment.trim(),
    processedAt = processedAt ?: incomingAt,
)

private fun SharedHistoryRow.toEntry(syncedAt: Long): SharedHistoryEntry = SharedHistoryEntry(
    remoteId = id,
    author = author.ifEmpty { "?" },
    phone = phone,
    address = address,
    district = district,
    bottles = bottles,
    comment = comment,
    processedAt = processedAt,
    syncedAt = syncedAt,
)
