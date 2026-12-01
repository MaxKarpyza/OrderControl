package ru.ordercontrol.data

import android.util.Log
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Одна строка, которую надо записать в таблицу. */
data class SheetWriteOrder(
    val address: String,
    val bottles: String,
    val comment: String,
    /** Район доставки: пишется в колонку `M` блока заказов. */
    val district: String = "",
    /** Заказ на «другой день»: строку помечаем цветом, дата неизвестна. */
    val otherDay: Boolean = false,
)

/** Строка из ответа скрипта: адрес и место, где она стоит или будет стоять. */
data class SheetWrittenRow(
    val address: String,
    /** 1-based номер строки вкладки. */
    val row: Int,
    /**
     * 0-based колонка блока с адресом. Скрипт пишет заказы в центральный
     * блок (`I`), поэтому по умолчанию `8`; старые версии скрипта колонку
     * не сообщают.
     */
    val column: Int = CENTRAL_BLOCK_COLUMN,
) {
    companion object {
        /** Центральный блок заказов: адрес в колонке `I` (0-based `8`). */
        const val CENTRAL_BLOCK_COLUMN = 8
    }
}

sealed interface SheetWriteResult {
    /**
     * @param written что скрипт записал во вкладку.
     * @param duplicates что скрипт пропустил: такая пара «адрес + бутыли»
     *   уже стоит во вкладке (дедупликация скрипта, версия 4; с версии 5 это
     *   список с номерами строк, раньше — счётчик). Повторная отправка после
     *   обрыва попадает сюда, и эти заказы тоже можно закрыть.
     * @param history чужие строки общей истории, привезённые тем же ответом;
     *   `null` — скрипт старый и историю не обменял: нужен отдельный запрос.
     * @param accepted идентификаторы своих строк истории, которые таблица
     *   приняла.
     */
    data class Success(
        val tab: String,
        val written: List<SheetWrittenRow>,
        val duplicates: List<SheetWrittenRow> = emptyList(),
        val history: List<SharedHistoryRow>? = null,
        val accepted: Set<String> = emptySet(),
    ) : SheetWriteResult

    /** Вкладки с таким именем нет: люди создают её сами. */
    data class TabMissing(val tab: String) : SheetWriteResult

    data class Failure(val reason: String) : SheetWriteResult

    /**
     * Запрос не дошёл до скрипта или ответ не пришёл.
     *
     * @param reason техническая причина (`SocketTimeoutException`, `SSLHandshakeException`
     *   и т. п.). Показывается оператору рядом с «нет сети»: без неё не отличить
     *   обрыв от блокировки и от таймаута, а лечатся они по-разному.
     */
    data class NoNetwork(val reason: String? = null) : SheetWriteResult
}

/**
 * Отправка заказов в Google Таблицу через Apps Script Web App.
 *
 * Скрипт живёт отдельно от приложения, поэтому здесь только HTTP: JSON на
 * входе, JSON на выходе, без авторизации. URL — константа сборки. Тем же
 * запросом можно обменяться общей историей: [operator] и [push] — необязательные
 * поля, скрипт версии 5 ответит `accepted` и `history`.
 */
class SheetWriteClient(private val endpointUrl: String = DEFAULT_ENDPOINT) {

    suspend fun write(
        tab: String,
        orders: List<SheetWriteOrder>,
        operator: String? = null,
        push: List<HistoryPushItem> = emptyList(),
    ): SheetWriteResult = withContext(Dispatchers.IO) {
        if (orders.isEmpty()) return@withContext SheetWriteResult.Success(tab, emptyList())

        val body = buildWriteBody(tab, orders, operator, push)

        // Одна повторная попытка: мобильная сеть рвёт соединение на ровном
        // месте, а скрипт дедуплицирует заказы, поэтому повтор безопасен.
        var lastError: IOException? = null
        repeat(ATTEMPTS) { attempt ->
            if (attempt > 0) delay(RETRY_DELAY_MS)
            val response = try {
                post(body)
            } catch (e: IOException) {
                lastError = e
                Log.w(TAG, "Запись в таблицу: попытка ${attempt + 1} не удалась", e)
                return@repeat
            }

            val responseBody = response.body
            if (responseBody == null) {
                Log.w(TAG, "Запись в таблицу: HTTP ${response.code} без JSON в теле")
                return@withContext SheetWriteResult.Failure("HTTP ${response.code}")
            }
            return@withContext parse(responseBody, tab)
        }

        SheetWriteResult.NoNetwork(reason = lastError?.let(::describe))
    }

    /** POST и чтение тела ответа; тело — `null`, если сервер ответил не 200. */
    private fun post(body: String): WebAppPost.Response =
        WebAppPost.post(endpointUrl, body, timeoutMs = TIMEOUT_MS)

    private fun parse(response: String, tab: String): SheetWriteResult {
        val json = try {
            JSONObject(response)
        } catch (_: Exception) {
            return SheetWriteResult.Failure("ответ не JSON")
        }

        if (!json.optBoolean("ok", false)) {
            return when (json.optString("error")) {
                "tab_not_found" -> SheetWriteResult.TabMissing(json.optString("tab", tab))
                else -> SheetWriteResult.Failure(json.optString("error", "ошибка скрипта"))
            }
        }

        // Нет поля history — скрипт старый: обмен не состоялся.
        val historyArray = json.optJSONArray("history")
        return SheetWriteResult.Success(
            tab = json.optString("tab", tab),
            written = parseWrittenRows(json.optJSONArray("written")),
            duplicates = parseWrittenRows(json.optJSONArray("duplicates")),
            history = historyArray?.let(::parseHistoryRows),
            accepted = if (historyArray != null) parseAccepted(json.optJSONArray("accepted")) else emptySet(),
        )
    }

    companion object {
        private const val TAG = "SheetWrite"

        /** Сколько раз пробуем отправить: первая попытка и один повтор. */
        private const val ATTEMPTS = 2

        private const val RETRY_DELAY_MS = 1_500L

        /**
         * Ответ на запись идёт дольше обмена историей: скрипт пишет заказы,
         * обновляет вкладку `history` и возвращает её целиком. 20 секунд на
         * слабой сети не хватало, и приложение показывало «нет сети», хотя
         * заказы уже были записаны.
         */
        private const val TIMEOUT_MS = 45_000

        /**
         * Веб-приложение Apps Script проекта «OrderControl таблица»
         * (см. doc/table-write.md). Меняется только новой сборкой.
         */
        const val DEFAULT_ENDPOINT =
            "https://script.google.com/macros/s/AKfycbx--hHP_xxnAL-_Hth_RPK8Rt7n1COT6SlpdBIi8qolJVcuWbhKzWKt1fUp_YOMwkXp-A/exec"
    }
}

/**
 * Причина обрыва коротко и по-русски.
 *
 * Оператору показывается рядом с «нет сети»: по ней видно, ждать ли
 * восстановления связи, искать VPN или сообщать о блокировке.
 */
internal fun describe(error: IOException): String = when (error) {
    is java.net.SocketTimeoutException -> "таймаут"
    is java.net.UnknownHostException -> "адрес не найден"
    is javax.net.ssl.SSLException -> "ошибка шифрования"
    is java.net.ConnectException -> "соединение отклонено"
    is java.net.SocketException -> "соединение сброшено"
    else -> error.javaClass.simpleName
}

/** Строки из `written`/`duplicates`: адрес, строка и, с версии 5, колонка. */
private fun parseWrittenRows(array: JSONArray?): List<SheetWrittenRow> = array?.let { rows ->
    buildList {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            add(
                SheetWrittenRow(
                    address = row.optString("address"),
                    row = row.optInt("row", 0),
                    column = row.optInt("column", SheetWrittenRow.CENTRAL_BLOCK_COLUMN),
                ),
            )
        }
    }
}.orEmpty()

/**
 * Тело POST-запроса: вкладка, список заказов и, опционально, обмен историей.
 *
 * Отдельно от клиента, чтобы состав запроса можно было проверить без сети.
 */
internal fun buildWriteBody(
    tab: String,
    orders: List<SheetWriteOrder>,
    operator: String? = null,
    push: List<HistoryPushItem> = emptyList(),
): String = JSONObject()
    .put("tab", tab)
    .put(
        "orders",
        JSONArray().apply {
            orders.forEach { order ->
                val json = JSONObject()
                orderFields(order).forEach { (key, value) -> json.put(key, value) }
                put(json)
            }
        },
    )
    .apply {
        // Обмен историей прикладывается только когда он есть: старый скрипт
        // лишних полей не ждёт, но чистота запроса тоже чего-то стоит.
        if (operator != null) {
            put("operator", operator)
            put(
                "push",
                JSONArray().apply {
                    push.forEach { item ->
                        val json = JSONObject()
                        pushFields(item).forEach { (key, value) -> json.put(key, value) }
                        put(json)
                    }
                },
            )
        }
    }
    .toString()

/**
 * Поля заказа, которые уходят скрипту.
 *
 * Отдельно от JSON: в JVM-тестах `org.json` — заглушка Android, которая
 * ничего не делает, поэтому состав запроса проверяется по этой карте.
 */
internal fun orderFields(order: SheetWriteOrder): Map<String, Any> = linkedMapOf(
    "address" to order.address,
    "bottles" to order.bottles,
    "comment" to order.comment,
    "district" to order.district,
    "otherDay" to order.otherDay,
)
