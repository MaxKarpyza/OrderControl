package ru.ordercontrol.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import ru.ordercontrol.domain.CloseReason

@Dao
interface CallRecordDao {

    @Query("SELECT * FROM call_records WHERE isProcessed = 0 ORDER BY incomingAt ASC, id ASC")
    fun observeOpen(): Flow<List<CallRecord>>

    @Query("SELECT * FROM call_records WHERE isProcessed = 0 ORDER BY incomingAt DESC, id DESC")
    suspend fun openRecords(): List<CallRecord>

    @Query("SELECT * FROM call_records WHERE isProcessed = 0 ORDER BY incomingAt DESC, id DESC LIMIT 1")
    suspend fun latestOpen(): CallRecord?

    @Query("SELECT * FROM call_records WHERE id = :id")
    suspend fun findById(id: Long): CallRecord?

    /**
     * Обработанные записи для вкладки истории: сначала те, что отметили
     * последними. Записи, закрытые системой (звонок исчез из журнала),
     * в историю не попадают — они не обработаны оператором.
     */
    @Query(
        "SELECT * FROM call_records WHERE isProcessed = 1 " +
            "AND closeReason IN (:reasons) ORDER BY processedAt DESC, id DESC",
    )
    fun observeHistory(reasons: List<CloseReason>): Flow<List<CallRecord>>

    @Query("SELECT * FROM call_records WHERE phoneNormalized = :phone AND isProcessed = 0 ORDER BY incomingAt DESC, id DESC LIMIT 1")
    suspend fun findOpenByPhone(phone: String): CallRecord?

    @Query("SELECT * FROM call_records WHERE isProcessed = 0 AND callLogId IS NOT NULL")
    suspend fun openWithCallLogId(): List<CallRecord>

    @Query(
        "SELECT * FROM call_records WHERE isProcessed = 0 AND incomingAt >= :from " +
            "AND incomingAt < :before ORDER BY incomingAt DESC, id DESC LIMIT 1",
    )
    suspend fun previousOpenBefore(from: Long, before: Long): CallRecord?

    @Query("SELECT COUNT(*) FROM call_records WHERE callLogId = :callLogId")
    suspend fun countByCallLogId(callLogId: Long): Long

    @Query(
        "SELECT * FROM call_records WHERE phoneNormalized = :phone AND id != :excludeId " +
            "AND bottlesText != '' ORDER BY incomingAt DESC, id DESC LIMIT 1",
    )
    suspend fun previousOrder(phone: String, excludeId: Long): CallRecord?

    @Query(
        "SELECT * FROM call_records WHERE isProcessed = 0 AND phoneNormalized IS NOT NULL " +
            "AND (displayName IS NULL OR displayName = '')",
    )
    suspend fun openWithoutName(): List<CallRecord>

    /**
     * Необработанные записи, помеченные как пропущенные.
     *
     * Их ещё можно «закрыть» перезвоном: если оператор перезвонил клиенту
     * и разговор состоялся, отметка «пропущен» снимается.
     */
    @Query(
        "SELECT * FROM call_records WHERE isProcessed = 0 AND isAnswered = 0 " +
            "AND phoneNormalized IS NOT NULL",
    )
    suspend fun openMissed(): List<CallRecord>

    /**
     * Снимает отметку «пропущен»: разговор с клиентом состоялся.
     *
     * @return число обновлённых строк: 0, если отметки уже не было.
     */
    @Query("UPDATE call_records SET isAnswered = 1 WHERE id = :id AND isAnswered = 0")
    suspend fun markAnswered(id: Long): Int

    @Insert
    suspend fun insert(record: CallRecord): Long

    @Update
    suspend fun update(record: CallRecord)

    @Query("UPDATE call_records SET displayName = :name WHERE id = :id")
    suspend fun updateName(id: Long, name: String)

    @Query("UPDATE call_records SET isProcessed = 1, processedAt = :at, closeReason = :reason WHERE isProcessed = 0")
    suspend fun closeAll(at: Long, reason: CloseReason)

    @Query("UPDATE call_records SET isProcessed = 1, processedAt = :at, closeReason = :reason WHERE id IN (:ids)")
    suspend fun closeIds(ids: List<Long>, at: Long, reason: CloseReason)

    /** Возвращает обработанную запись в необработанные, снимая отметки закрытия. */
    @Query(
        "UPDATE call_records SET isProcessed = 0, processedAt = NULL, closeReason = NULL, " +
            "sheetMatchKey = NULL WHERE id = :id",
    )
    suspend fun reopen(id: Long)

    /**
     * Необработанные записи с адресом — кандидаты для сверки с таблицей.
     *
     * Адресом считается и имя контакта: если оператор не ввёл свой адрес,
     * доставка идёт по контакту. «Не клиент» и неотвеченные пропущенные
     * не кандидаты: отправка в таблицу их всё равно не пишет.
     */
    @Query(
        "SELECT * FROM call_records WHERE isProcessed = 0 AND (" +
            "addressText != '' OR trim(displayName) != '') " +
            "AND isSkipped = 0 AND (isAnswered IS NULL OR isAnswered != 0) " +
            "ORDER BY incomingAt DESC",
    )
    suspend fun openWithAddress(): List<CallRecord>

    /**
     * Ключи строк таблицы, уже израсходованные прошлыми проверками.
     */
    @Query("SELECT sheetMatchKey FROM call_records WHERE sheetMatchKey IS NOT NULL")
    suspend fun usedSheetKeys(): List<String>

    /**
     * Привязывает запись к системному журналу, когда журнал догнал звонок.
     * Уже привязанную запись не трогаем.
     */
    @Query("UPDATE call_records SET callLogId = :callLogId WHERE id = :id AND callLogId IS NULL")
    suspend fun setCallLogId(id: Long, callLogId: Long): Int

    /** Записи известных номеров без привязки к журналу (в том числе обработанные). */
    @Query(
        "SELECT * FROM call_records WHERE isManual = 0 AND callLogId IS NULL " +
            "AND phoneNormalized IS NOT NULL AND incomingAt >= :since " +
            "ORDER BY incomingAt ASC, id ASC",
    )
    suspend fun recordsWithoutCallLogId(since: Long): List<CallRecord>

    /** Не ручные записи в окне времени: нужны, чтобы не отдать их строку журнала чужому звонку. */
    @Query(
        "SELECT * FROM call_records WHERE isManual = 0 AND incomingAt BETWEEN :from AND :to " +
            "ORDER BY incomingAt ASC, id ASC",
    )
    suspend fun recordsBetween(from: Long, to: Long): List<CallRecord>

    /** Все идентификаторы журнала, уже привязанные к записям. */
    @Query("SELECT callLogId FROM call_records WHERE callLogId IS NOT NULL")
    suspend fun usedCallLogIds(): List<Long>

    /**
     * Необработанные записи без номера: прошивка не отдала его вовремя.
     *
     * Ручные записи пропускаются: у них звонка не было, и номер им
     * подставлять неоткуда.
     */
    @Query(
        "SELECT * FROM call_records WHERE isProcessed = 0 AND phoneNormalized IS NULL " +
            "AND isManual = 0",
    )
    suspend fun openWithoutNumber(): List<CallRecord>

    /** Есть ли уже запись об этом звонке — неважно, обработанная или нет. */
    @Query(
        "SELECT COUNT(*) FROM call_records WHERE phoneNormalized = :phone " +
            "AND incomingAt BETWEEN :from AND :to",
    )
    suspend fun countNear(phone: String, from: Long, to: Long): Long

    /**
     * Дозаполняет номер, когда он нашёлся в журнале позже.
     * Уже известный номер не перезаписываем.
     */
    @Query(
        "UPDATE call_records SET phoneNormalized = :phone, displayName = :name, " +
            "callLogId = :callLogId WHERE id = :id AND phoneNormalized IS NULL",
    )
    suspend fun setNumber(id: Long, phone: String, name: String?, callLogId: Long?): Int

    /**
     * Закрывает запись строкой таблицы.
     *
     * @return число обновлённых строк: 0, если запись уже закрыта параллельно.
     */
    @Query(
        "UPDATE call_records SET isProcessed = 1, processedAt = :at, closeReason = :reason, " +
            "sheetMatchKey = :sheetKey WHERE id = :id AND isProcessed = 0",
    )
    suspend fun closeBySheet(id: Long, at: Long, reason: CloseReason, sheetKey: String): Int

    /**
     * Закрывает запись после того, как приложение само записало её в таблицу:
     * отметка о записи ставится вместе с закрытием, одним запросом.
     *
     * @return число обновлённых строк: 0, если запись уже закрыта параллельно.
     */
    @Query(
        "UPDATE call_records SET isProcessed = 1, processedAt = :at, closeReason = :reason, " +
            "sheetMatchKey = :sheetKey, sheetWrittenAt = :at " +
            "WHERE id = :id AND isProcessed = 0",
    )
    suspend fun closeWrittenBySheet(id: Long, at: Long, reason: CloseReason, sheetKey: String): Int

    /** Записи, которые приложение писало в таблицу начиная с [from]. */
    @Query(
        "SELECT * FROM call_records WHERE sheetWrittenAt IS NOT NULL AND sheetWrittenAt >= :from " +
            "ORDER BY incomingAt DESC",
    )
    suspend fun writtenSince(from: Long): List<CallRecord>

    /** Снимает отметку «писала в таблицу»: адрес снова считается новым. */
    @Query("UPDATE call_records SET sheetWrittenAt = NULL WHERE id IN (:ids)")
    suspend fun clearSheetWritten(ids: List<Long>)

    /**
     * Обработанные записи, ещё не отправленные в общую историю операторов.
     *
     * Берутся только записи с телефоном: ради номера общая история и нужна.
     * «Не клиент» и неотвеченные пропущенные не отправляются: коллеги читают
     * историю как список заказов. Окно ограничено сроком хранения строки во
     * вкладке — то, что старше, всё равно удалится раньше, чем его
     * кто-нибудь прочитает.
     */
    @Query(
        "SELECT * FROM call_records WHERE isProcessed = 1 AND closeReason IN (:reasons) " +
            "AND phoneNormalized IS NOT NULL AND phoneNormalized != '' " +
            "AND isSkipped = 0 AND (isAnswered IS NULL OR isAnswered != 0) " +
            "AND historySentAt IS NULL AND processedAt >= :since ORDER BY processedAt ASC",
    )
    suspend fun unsentToHistory(reasons: List<CloseReason>, since: Long): List<CallRecord>

    /** Отмечает записи отправленными в общую историю. */
    @Query("UPDATE call_records SET historySentAt = :at WHERE id IN (:ids)")
    suspend fun markHistorySent(ids: List<Long>, at: Long)
}
