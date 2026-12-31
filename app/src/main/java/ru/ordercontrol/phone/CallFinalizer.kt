package ru.ordercontrol.phone

import kotlinx.coroutines.sync.withLock
import ru.ordercontrol.data.CallRepository
import ru.ordercontrol.domain.PhoneNormalizer

/**
 * Превращает завершившийся звонок в запись.
 *
 * Запись создаётся сразу и без ожидания. Журнал нужен только как подсказка
 * для номера: некоторые прошивки не отдают номер в `PHONE_STATE`. Ждать
 * журнал нельзя — ресиверу отведено около 10 секунд, а на холодном старте
 * это время уходит на инициализацию базы. Поэтому журнал опрашивается один
 * раз, а если он ещё не обновился, номер дозаполняется позже в [CallSync].
 */
class CallFinalizer(
    private val calls: CallRepository,
    private val callLog: CallLogSource,
) {

    /**
     * Создаёт запись о завершившемся звонке.
     *
     * Номер берётся из `PHONE_STATE`, а при его отсутствии — из журнала,
     * если журнал уже содержит свободную строку этого звонка. Строка,
     * уже принадлежащая другой записи, не переиспользуется: иначе новый
     * звонок получал бы номер предыдущего и склеивался с его карточкой.
     * В любом случае запись создаётся сразу.
     *
     * Тело выполняется под процесс-широким локом [CallWrites]: иначе
     * восстановление на холодном старте задваивало бы эту запись.
     */
    suspend fun resolve(session: CallSession): Long? = CallWrites.mutex.withLock {
        val sessionNumber = PhoneNormalizer.normalize(session.number)
        val now = System.currentTimeMillis()

        val entries = if (callLog.hasPermission()) {
            callLog.incomingBetween(
                session.startedAt - MATCH_RANGE_MS,
                session.startedAt + MATCH_RANGE_MS,
            )
        } else {
            emptyList()
        }
        val nearby = calls.recordsBetween(
            from = session.startedAt - MATCH_RANGE_MS,
            to = session.startedAt + MATCH_RANGE_MS,
        )
        val claimed = CallLogMatcher.claimedEntryIds(
            records = nearby.map {
                CallLogRecordRef(
                    recordId = it.id,
                    phone = it.phoneNormalized,
                    incomingAt = it.incomingAt,
                    callLogId = it.callLogId,
                )
            },
            entries = entries,
        )

        val entry = pickEntry(session, sessionNumber, entries, claimed)
        // Время ответа журнал пишет только для отвеченного звонка, а в сессии
        // есть только начало звонка: если журнал уже знает звонок, его
        // длительность точнее.
        val durationSec = entry
            ?.durationSec
            ?.takeIf { it > 0 }
            ?: session.durationSecAt(now)

        if (sessionNumber != null) {
            val matchedEntry = entry?.takeIf {
                PhoneNormalizer.normalize(it.number) == sessionNumber
            }
            return@withLock calls.registerIncoming(
                numberRaw = session.number,
                answered = session.answered,
                incomingAt = session.startedAt,
                callLogId = matchedEntry?.id,
                durationSec = durationSec,
            )
        }

        // Номер пустой. Журнал мог ещё не обновиться — тогда создаётся
        // запись без номера, а номер появится при следующей сверке.
        if (entry != null) {
            return@withLock calls.registerIncoming(
                numberRaw = entry.number,
                answered = entry.answered,
                incomingAt = entry.date,
                callLogId = entry.id,
                durationSec = durationSec,
            )
        }

        calls.registerIncoming(
            numberRaw = null,
            answered = session.answered,
            incomingAt = session.startedAt,
            callLogId = null,
            durationSec = durationSec,
        )
    }

    /**
     * Свободная строка журнала для сессии.
     *
     * При известном номере берётся только строка с тем же номером. При
     * пустом — ближайшая по времени свободная строка: строки, которые уже
     * объясняются существующими записями, в [claimed] и не выбираются.
     */
    private fun pickEntry(
        session: CallSession,
        sessionNumber: String?,
        entries: List<CallLogEntry>,
        claimed: Set<Long>,
    ): CallLogEntry? {
        val from = session.startedAt - CallLogMatcher.SKEW_MS
        val to = session.startedAt + CallLogMatcher.LATE_MS
        return entries.asSequence()
            .filter { it.id !in claimed && it.date in from..to }
            .filter { entry ->
                sessionNumber == null ||
                    PhoneNormalizer.normalize(entry.number) == sessionNumber
            }
            .minByOrNull { kotlin.math.abs(it.date - session.startedAt) }
    }

    /**
     * Запасная длительность из сессии: когда журнал ещё не обновился.
     *
     * Разговор считается от начала звонка — момента ответа прошивка не
     * сообщает, поэтому сюда попадает и время дозвона. У неотвеченного
     * звонка длительности нет: он не разговор.
     */
    private fun CallSession.durationSecAt(endedAt: Long): Int? =
        if (!answered) {
            null
        } else {
            ((endedAt - startedAt) / 1000).toInt().takeIf { it > 0 }
        }

    internal companion object {
        /** Насколько широко вокруг начала звонка искать журнал и записи. */
        const val MATCH_RANGE_MS = 5 * 60 * 1000L
    }
}
