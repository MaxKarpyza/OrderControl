package ru.ordercontrol.phone

import android.content.Context
import androidx.core.content.edit
import ru.ordercontrol.domain.PhoneNormalizer

/** Состояние одного текущего звонка. */
data class CallSession(
    val subscriptionId: Int,
    val number: String?,
    val startedAt: Long,
    val answered: Boolean,
    /** Время последнего `RINGING` этого звонка: по нему склеиваются повторы. */
    val ringAt: Long = startedAt,
    /** Уникальный номер сессии в хранилище: на одной SIM может быть несколько звонков. */
    val id: Long = startedAt,
)

/**
 * Минимальный шов хранения: логика [CallSessionStore] остаётся чистым Kotlin
 * и тестируется без Android. Значение `null` в [apply] означает удаление ключа.
 */
internal interface SessionStorage {

    /** Текущее содержимое хранилища: ключ → строка. */
    fun load(): Map<String, String>

    /** Атомарно применяет изменения. */
    fun apply(changed: Map<String, String?>)
}

/** Android-реализация [SessionStorage] поверх SharedPreferences. */
internal class PrefsSessionStorage(context: Context) : SessionStorage {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): Map<String, String> =
        prefs.all.mapNotNull { (key, value) -> (value as? String)?.let { key to it } }.toMap()

    override fun apply(changed: Map<String, String?>) {
        prefs.edit(commit = true) {
            changed.forEach { (key, value) ->
                if (value == null) remove(key) else putString(key, value)
            }
        }
    }

    private companion object {
        const val PREFS_NAME = "call_sessions"
    }
}

/**
 * Состояние текущих звонков, переживающее пересоздание процесса ресивера.
 *
 * Хранит список сессий, а не одну на SIM: звонок на второй SIM, второй звонок
 * на той же SIM (call waiting) и звонок, пришедший сразу после предыдущего,
 * не должны затирать или обрывать уже идущий разговор.
 *
 * @param now источник текущего времени, подменяется в тестах.
 */
internal class CallSessionStore(
    private val storage: SessionStorage,
    private val now: () -> Long = System::currentTimeMillis,
) {

    /**
     * Начало входящего звонка.
     *
     * Прошивки присылают `RINGING` по нескольку раз, причём номер приходит
     * не в каждом событии. Поэтому уже известный номер не затирается пустым,
     * а время начала остаётся самым ранним: по нему ищется запись в журнале.
     * Повтор склеивается только с ещё не отвеченным звонком той же SIM (или
     * с неизвестной SIM) и только в пределах короткого окна, чтобы новый
     * звонок после потерянного `IDLE` не приклеился к старому.
     */
    fun start(subscriptionId: Int, number: String?, at: Long) {
        val sessions = active()
        val duplicate = sessions
            .filter { !it.answered }
            .filter { subscriptionCompatible(it.subscriptionId, subscriptionId) }
            .filter { numbersCompatible(it.number, number) }
            .filter { kotlin.math.abs(at - it.ringAt) <= RING_DEDUPE_MS }
            .maxByOrNull { it.ringAt }

        if (duplicate != null) {
            val merged = duplicate.copy(
                subscriptionId = if (
                    duplicate.subscriptionId == UNKNOWN_SUBSCRIPTION && subscriptionId >= 0
                ) {
                    subscriptionId
                } else {
                    duplicate.subscriptionId
                },
                number = duplicate.number ?: number,
                startedAt = minOf(duplicate.startedAt, at),
                ringAt = maxOf(duplicate.ringAt, at),
            )
            storage.apply(mapOf(key(merged.id) to encode(merged)))
            return
        }

        val id = maxOf(now(), (sessions.maxOfOrNull { it.id } ?: 0L) + 1L)
        val session = CallSession(
            subscriptionId = subscriptionId,
            number = number,
            startedAt = at,
            answered = false,
            ringAt = at,
            id = id,
        )
        storage.apply(mapOf(key(id) to encode(session)))
    }

    /**
     * Разговор начался.
     *
     * Отвечается самый свежий ещё не отвеченный звонок: сначала своей SIM,
     * затем с неизвестной SIM (прошивка не всегда присылает `subscription`),
     * затем любой оставшийся — `OFFHOOK` без совпадения по SIM всё равно
     * должен пометить входящий, а не превратить его в исходящий.
     *
     * @return `true`, если был входящий звонок. `false` значит, что звонок
     *         исходящий: у входящего есть `RINGING`, у исходящего только
     *         `OFFHOOK`.
     */
    fun markAnswered(subscriptionId: Int): Boolean {
        val sessions = active()
        if (sessions.isEmpty()) return false

        val ringing = sessions.filter { !it.answered }
        if (ringing.isEmpty()) {
            // Повторный OFFHOOK уже отвеченного звонка (или его продолжение):
            // это не исходящий звонок.
            val answered = if (subscriptionId >= 0) {
                sessions.filter {
                    it.subscriptionId == subscriptionId ||
                        it.subscriptionId == UNKNOWN_SUBSCRIPTION
                }
            } else {
                sessions
            }
            return answered.isNotEmpty()
        }

        val target = if (subscriptionId < 0) {
            ringing.maxByOrNull { it.ringAt }
        } else {
            ringing.filter { it.subscriptionId == subscriptionId }.maxByOrNull { it.ringAt }
                ?: ringing.filter { it.subscriptionId == UNKNOWN_SUBSCRIPTION }
                    .maxByOrNull { it.ringAt }
                ?: ringing.maxByOrNull { it.ringAt }
        } ?: return false

        save(target.copy(answered = true))
        return true
    }

    /**
     * Исходящий звонок: входящего сеанса нет, а трубку уже взяли.
     *
     * Отметка хранится по SIM, чтобы конец входящего звонка на одной SIM
     * не снимал отметку исходящего на другой. Номер SIM может не прийти —
     * тогда метка общая ([UNKNOWN_SUBSCRIPTION]).
     */
    fun markOutgoing(subscriptionId: Int = UNKNOWN_SUBSCRIPTION) {
        storage.apply(mapOf(outgoingKey(subscriptionId) to OUTGOING_VALUE))
    }

    /**
     * Исходящий звонок закончился.
     *
     * @return `true`, если исходящий звонок действительно был.
     */
    fun clearOutgoing(subscriptionId: Int = UNKNOWN_SUBSCRIPTION): Boolean {
        val outgoingKeys = storage.load().keys
            .filter { it.startsWith(OUTGOING_PREFIX) }
            .filter { it.removePrefix(OUTGOING_PREFIX).toIntOrNull() != null }
        if (outgoingKeys.isEmpty()) return false

        val target = if (subscriptionId < 0) {
            outgoingKeys
        } else {
            val exact = outgoingKey(subscriptionId).takeIf { it in outgoingKeys }
            val unknown = outgoingKey(UNKNOWN_SUBSCRIPTION).takeIf { it in outgoingKeys }
            listOfNotNull(exact ?: unknown).takeIf { it.isNotEmpty() } ?: return false
        }
        if (target.isEmpty()) return false

        storage.apply(target.associateWith { null })
        return true
    }

    fun active(): List<CallSession> {
        val nowMs = now()
        val map = storage.load()
        val removed = mutableMapOf<String, String?>()
        val live = ArrayList<CallSession>()
        for (key in map.keys.filter { it.startsWith(KEY_PREFIX) }) {
            val session = decode(map.getValue(key))
            if (session == null) {
                // Старый формат после обновления приложения или битая запись.
                removed[key] = null
                continue
            }
            // Ребут в разгар звонка оставляет фантомную сессию: старая
            // сессия к текущему звонку отношения не имеет. Неотвеченная
            // сессия старше времени дозвона — тоже фантом (потерянный IDLE).
            val expired = nowMs - session.startedAt > MAX_SESSION_MS ||
                (!session.answered && nowMs - session.ringAt > MAX_UNANSWERED_SESSION_MS)
            if (expired) {
                removed[key] = null
            } else {
                live += session
            }
        }
        if (removed.isNotEmpty()) {
            storage.apply(removed)
        }
        return live
    }

    /**
     * Забирает и удаляет завершившиеся сессии; `-1` — для события без
     * номера SIM.
     *
     * Если на SIM одновременно отвеченный разговор и новый звонок (или
     * звонок на другой SIM), `IDLE` завершает только отвеченные сессии:
     * ещё звонящий/неотвеченный звонок остаётся жить до своего `OFFHOOK`
     * и `IDLE`. Без номера SIM берётся один звонок — самый ранний из
     * отвеченных (или самый ранний неотвеченный), а не все сразу.
     */
    fun finish(subscriptionId: Int): List<CallSession> {
        val all = active()
        if (all.isEmpty()) return emptyList()

        val candidates = if (subscriptionId < 0) {
            all
        } else {
            all.filter { it.subscriptionId == subscriptionId }.ifEmpty {
                all.filter { it.subscriptionId == UNKNOWN_SUBSCRIPTION }
            }
        }
        if (candidates.isEmpty()) return emptyList()

        val answered = candidates.filter { it.answered }
        val target = if (answered.isNotEmpty()) {
            if (subscriptionId < 0) {
                val earliest = answered.minByOrNull { it.startedAt }!!
                answered.filter { it.subscriptionId == earliest.subscriptionId }
            } else {
                answered
            }
        } else {
            listOf(candidates.minByOrNull { it.ringAt }!!)
        }

        storage.apply(target.associate { key(it.id) to null })
        return target.sortedBy { it.startedAt }
    }

    private fun save(session: CallSession) {
        storage.apply(mapOf(key(session.id) to encode(session)))
    }

    private fun subscriptionCompatible(a: Int, b: Int): Boolean =
        a == b || a == UNKNOWN_SUBSCRIPTION || b == UNKNOWN_SUBSCRIPTION

    private fun numbersCompatible(first: String?, second: String?): Boolean {
        val a = PhoneNormalizer.normalize(first)
        val b = PhoneNormalizer.normalize(second)
        return a == null || b == null || a == b
    }

    private fun key(id: Long): String = "$KEY_PREFIX$id"

    private fun outgoingKey(subscriptionId: Int): String = "$OUTGOING_PREFIX$subscriptionId"

    private fun encode(session: CallSession): String = listOf(
        session.id.toString(),
        session.subscriptionId.toString(),
        session.number.orEmpty(),
        session.startedAt.toString(),
        if (session.answered) "1" else "0",
        session.ringAt.toString(),
    ).joinToString(SEPARATOR)

    private fun decode(raw: String): CallSession? {
        val parts = raw.split(SEPARATOR)
        if (parts.size != 6) return null
        val id = parts[0].toLongOrNull() ?: return null
        val subscriptionId = parts[1].toIntOrNull() ?: return null
        val startedAt = parts[3].toLongOrNull() ?: return null
        val ringAt = parts[5].toLongOrNull() ?: startedAt
        return CallSession(
            subscriptionId = subscriptionId,
            number = parts[2].takeIf { it.isNotEmpty() },
            startedAt = startedAt,
            answered = parts[4] == "1",
            ringAt = ringAt,
            id = id,
        )
    }

    internal companion object {
        const val KEY_PREFIX = "session_"
        const val OUTGOING_PREFIX = "outgoing_"
        const val KEY_OUTGOING = "outgoing_active"
        const val OUTGOING_VALUE = "1"
        const val SEPARATOR = "\u001F"

        /** Номер SIM не пришёл в extra `subscription`. */
        const val UNKNOWN_SUBSCRIPTION = -1

        /** Срок жизни сессии: фантом после ребута не переживает звонок. */
        const val MAX_SESSION_MS = 10 * 60 * 1000L

        /** Сколько ещё не отвеченный звонок считается звонящим (потерянный IDLE). */
        const val MAX_UNANSWERED_SESSION_MS = 2 * 60 * 1000L

        /** Окно склейки повторных `RINGING` одного звонка. */
        const val RING_DEDUPE_MS = 10 * 1000L
    }
}
