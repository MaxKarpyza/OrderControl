package ru.ordercontrol.ui.list

import android.app.Application
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.text.Collator
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import ru.ordercontrol.AppGraph
import ru.ordercontrol.R
import ru.ordercontrol.data.OpenCallItem
import ru.ordercontrol.data.SheetCheckOutcome
import ru.ordercontrol.data.SheetFetchResult
import ru.ordercontrol.data.SheetTab
import ru.ordercontrol.data.SheetWriteOutcome
import ru.ordercontrol.data.SheetWriteProgress
import ru.ordercontrol.domain.AmbiguousMatch
import ru.ordercontrol.domain.UnprocessedSort
import ru.ordercontrol.phone.CallSync
import ru.ordercontrol.widget.WidgetRefresh

/** Состояние ручной проверки необработанных записей по Google Таблице. */
enum class SheetCheckPhase { Idle, Loading, Done, Error }

/** Состояние отправки заказов в таблицу. */
enum class SheetWritePhase { Idle, Writing, Done, Error }

class UnprocessedViewModel(application: Application) : AndroidViewModel(application) {

    /** Записи в исходном порядке: пересортировываются при смене настройки. */
    private var loadedItems: List<OpenCallItem> = emptyList()

    /** Порядок записей: сохраняется в настройках, вкладка подхватывает сразу. */
    private var sort: UnprocessedSort = UnprocessedSort.DEFAULT

    /** Сравнение русских букв по алфавиту, а не по кодам символов. */
    private val collator: Collator = Collator.getInstance(Locale("ru"))
        .apply { strength = Collator.PRIMARY }

    var items by mutableStateOf<List<OpenCallItem>>(emptyList())
        private set

    var loading by mutableStateOf(true)
        private set

    var processing by mutableStateOf(false)
        private set

    /** Отложенная отправка в общую историю: несколько отметок — один запрос. */
    private var historySyncJob: Job? = null

    var message by mutableStateOf<String?>(null)
        private set

    var sheetPhase by mutableStateOf(SheetCheckPhase.Idle)
        private set

    /** Итог проверки или текст ошибки для диалога. */
    var sheetMessage by mutableStateOf<String?>(null)
        private set

    /** Неполные совпадения, ждущие подтверждения оператором. */
    var sheetAmbiguous by mutableStateOf<List<AmbiguousMatch>>(emptyList())
        private set

    /** Сколько записей закрыто при расхождении количества с таблицей. */
    var sheetBottleMismatchCount by mutableIntStateOf(0)
        private set

    /** Пояснение, почему ничего не закрылось (нет адресов, адреса не совпали). */
    var sheetHint by mutableStateOf<String?>(null)
        private set

    /** Скачанные вкладки: повторная сверка после подтверждения синонима идёт без сети. */
    private var sheetTabs: List<SheetTab> = emptyList()

    var writePhase by mutableStateOf(SheetWritePhase.Idle)
        private set

    /** Прогресс записи: сколько сделано из скольких. */
    var writeProgress by mutableStateOf<SheetWriteProgress?>(null)
        private set

    var writeOutcome by mutableStateOf<SheetWriteOutcome?>(null)
        private set

    /** Текст ошибки, когда запись не удалась целиком. */
    var writeError by mutableStateOf<String?>(null)
        private set

    private var writeJob: Job? = null

    /** Автозакрытие итога при полном успехе: отдельный Job, чтобы отменять. */
    private var writeAutoDismissJob: Job? = null

    init {
        observeItems()
        observeSort()
    }

    private fun observeItems() {
        viewModelScope.launch {
            try {
                AppGraph.calls.observeOpenItems().collectLatest { records ->
                    loadedItems = records
                    items = sorted(records)
                    loading = false
                }
            } catch (_: Exception) {
                loading = false
                message = getApplication<Application>().getString(R.string.main_error)
            }
        }
    }

    private fun observeSort() {
        viewModelScope.launch {
            AppGraph.settings.unprocessedSort.collectLatest { value ->
                sort = value
                items = sorted(loadedItems)
            }
        }
    }

    /** Сортирует записи по выбранному в настройках порядку. */
    private fun sorted(records: List<OpenCallItem>): List<OpenCallItem> = when (sort) {
        UnprocessedSort.TIME_EARLIER -> records.sortedWith(
            compareBy({ it.record.incomingAt }, { it.record.id }),
        )

        UnprocessedSort.TIME_LATER -> records.sortedWith(
            compareByDescending<OpenCallItem> { it.record.incomingAt }
                .thenByDescending { it.record.id },
        )

        UnprocessedSort.ALPHABET -> records.sortedWith(
            Comparator<OpenCallItem> { a, b -> collator.compare(a.alphabetKey(), b.alphabetKey()) }
                .thenBy { it.record.incomingAt },
        )

        UnprocessedSort.DISTRICT -> records.sortedWith(
            Comparator<OpenCallItem> { a, b ->
                val first = a.record.district.orEmpty().trim()
                val second = b.record.district.orEmpty().trim()
                when {
                    first.isEmpty() && second.isEmpty() -> 0
                    first.isEmpty() -> 1
                    second.isEmpty() -> -1
                    else -> collator.compare(first, second)
                }
            }.thenBy { it.record.incomingAt },
        )
    }

    /** Что читать в алфавитном порядке: имя клиента, адрес, затем номер. */
    private fun OpenCallItem.alphabetKey(): String =
        record.displayName?.takeIf { it.isNotBlank() }
            ?: record.deliveryAddress.takeIf { it.isNotBlank() }
            ?: record.phoneNormalized.orEmpty()

    fun refresh() {
        viewModelScope.launch {
            val context = getApplication<Application>()
            try {
                // Восстановление пропущенных звонков делает App при старте
                // процесса; здесь только сверка уже имеющихся записей.
                CallSync.sync(context)
                AppGraph.calls.refreshNamesFromContacts()
            } catch (_: Exception) {
                message = context.getString(R.string.main_error)
            } finally {
                // Сверка могла закрыть записи, удалённые из журнала звонков, —
                // счётчик на виджетах нужно пересчитать даже при ошибке выше.
                WidgetRefresh.updateAll(context)
                loading = false
            }
        }
    }

    fun processAll() {
        if (processing) return
        viewModelScope.launch {
            processing = true
            val context = getApplication<Application>()
            try {
                AppGraph.calls.markAllProcessed()
                WidgetRefresh.updateAll(context)
                message = context.getString(R.string.main_processed_toast)
                syncSharedHistory()
            } catch (_: Exception) {
                message = context.getString(R.string.main_error)
            } finally {
                processing = false
            }
        }
    }

    /** Отмечает обработанной одну запись из списка. */
    fun markProcessed(recordId: Long) {
        viewModelScope.launch {
            val context = getApplication<Application>()
            try {
                AppGraph.calls.markProcessed(recordId)
                WidgetRefresh.updateAll(context)
                message = context.getString(R.string.main_one_processed_toast)
                syncSharedHistory()
            } catch (_: Exception) {
                message = context.getString(R.string.main_error)
            }
        }
    }

    /**
     * Отправляет только что закрытые записи в общую историю операторов.
     *
     * Прогресс показывать не нужно: это служебное действие, но другие
     * операторы должны увидеть обработку сразу, а не после следующей записи
     * в таблицу. Пауза нужна, чтобы отметка нескольких записей подряд
     * обошлась одним запросом.
     */
    private fun syncSharedHistory(immediately: Boolean = false) {
        historySyncJob?.cancel()
        historySyncJob = viewModelScope.launch {
            if (!immediately) delay(HISTORY_SYNC_DELAY_MS)
            runCatching { AppGraph.historySync.sync() }
        }
    }

    /**
     * Пропущенный звонок помечается принятым: оператор ответил клиенту.
     */
    fun markAnswered(recordId: Long) {
        viewModelScope.launch {
            val context = getApplication<Application>()
            try {
                AppGraph.calls.markAnswered(recordId)
                WidgetRefresh.updateAll(context)
                message = context.getString(R.string.main_answered_toast)
            } catch (_: Exception) {
                message = context.getString(R.string.main_error)
            }
        }
    }

    /** Заказ введён вручную: сообщаем, что он попал в список. */
    fun notifyManualAdded() {
        message = getApplication<Application>().getString(R.string.manual_saved)
    }

    /** Снимает отметку «ранее обработана»: адрес снова пойдёт в таблицу. */
    fun clearWrittenBefore(recordId: Long) {
        viewModelScope.launch {
            val context = getApplication<Application>()
            try {
                AppGraph.calls.clearWrittenMark(recordId)
                message = context.getString(R.string.main_written_mark_cleared)
            } catch (_: Exception) {
                message = context.getString(R.string.main_error)
            }
        }
    }

    /** Скачивает вкладки таблицы и сразу сверяет с ними необработанные записи. */
    fun checkSheet() {
        if (sheetPhase == SheetCheckPhase.Loading) return
        viewModelScope.launch {
            val context = getApplication<Application>()
            sheetPhase = SheetCheckPhase.Loading
            sheetMessage = null
            sheetAmbiguous = emptyList()
            sheetBottleMismatchCount = 0
            sheetHint = null
            // Прошлые вкладки больше не нужны: они держатся в памяти только
            // до конца текущей проверки.
            sheetTabs = emptyList()
            try {
                when (val result = AppGraph.sheetChecks.check()) {
                    is SheetFetchResult.Success -> {
                        sheetTabs = result.tabs
                        showOutcome(AppGraph.sheetChecks.apply(result.tabs))
                        // Сверка могла закрыть записи — делимся ими сразу.
                        syncSharedHistory()
                    }

                    is SheetFetchResult.NoNetwork -> {
                        Log.w(TAG, "Проверка таблицы: нет сети")
                        fail(R.string.sheet_no_network)
                    }

                    is SheetFetchResult.Failure -> {
                        Log.w(TAG, "Проверка таблицы: ${result.reason}")
                        fail(R.string.sheet_failure, result.reason)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Проверка таблицы упала", e)
                fail(R.string.sheet_failure, e.message)
            }
            WidgetRefresh.updateAll(context)
        }
    }

    /**
     * Запоминает пару адресов как синоним и сразу повторяет проверку по тем же
     * вкладкам: теперь адрес считается точным и запись закроется.
     */
    fun confirmSheetAlias(match: AmbiguousMatch) {
        if (sheetPhase == SheetCheckPhase.Loading) return
        viewModelScope.launch {
            val context = getApplication<Application>()
            sheetPhase = SheetCheckPhase.Loading
            try {
                AppGraph.sheetChecks.confirmAlias(match.recordAddress, match.row.address)
                message = context.getString(R.string.sheet_alias_saved)
                showOutcome(AppGraph.sheetChecks.apply(sheetTabs))
                syncSharedHistory()
            } catch (e: Exception) {
                Log.e(TAG, "Не удалось сохранить синоним", e)
                fail(R.string.sheet_alias_error)
            }
            WidgetRefresh.updateAll(context)
        }
    }

    /** Запоминает, что это разные адреса, и убирает пару из списка. */
    fun rejectSheetAlias(match: AmbiguousMatch) {
        if (sheetPhase == SheetCheckPhase.Loading) return
        viewModelScope.launch {
            try {
                AppGraph.sheetChecks.rejectAlias(match.recordAddress, match.row.address)
                sheetAmbiguous = sheetAmbiguous.filterNot {
                    it.recordId == match.recordId && it.row == match.row
                }
                message = getApplication<Application>()
                    .getString(R.string.sheet_alias_rejected)
            } catch (e: Exception) {
                Log.e(TAG, "Не удалось запомнить отказ", e)
                fail(R.string.sheet_alias_error)
            }
        }
    }

    /** Закрывает диалог результата проверки и освобождает скачанные вкладки. */
    fun dismissSheetResult() {
        sheetPhase = SheetCheckPhase.Idle
        sheetMessage = null
        sheetAmbiguous = emptyList()
        sheetHint = null
        // Скачанные таблицы нужны были только для подтверждения синонимов,
        // пока открыт диалог. Дальше они не нужны.
        sheetTabs = emptyList()
    }

    override fun onCleared() {
        writeJob?.cancel()
        writeJob = null
        writeAutoDismissJob?.cancel()
        writeAutoDismissJob = null
        sheetTabs = emptyList()
        super.onCleared()
    }

    fun consumeMessage() {
        message = null
    }

    /**
     * Записывает заказы в таблицу: адреса → скрипт → перечитывание листа →
     * закрытие подтверждённых. Прогресс виден оператору, действие можно
     * остановить — тогда записанное уже подтверждённое всё равно закроется,
     * а остальное останется в необработанных.
     */
    fun sendToSheet() {
        if (writePhase == SheetWritePhase.Writing) return
        writeAutoDismissJob?.cancel()
        writeAutoDismissJob = null
        writeJob = viewModelScope.launch {
            val context = getApplication<Application>()
            writePhase = SheetWritePhase.Writing
            writeOutcome = null
            writeError = null
            writeProgress = SheetWriteProgress(done = 0, total = items.size, address = "")
            try {
                writeOutcome = AppGraph.sheetWrites.send { progress ->
                    writeProgress = progress
                }
                writePhase = SheetWritePhase.Done
            } catch (e: CancellationException) {
                Log.i(TAG, "Запись в таблицу остановлена оператором")
                writePhase = SheetWritePhase.Idle
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Запись в таблицу упала", e)
                writeError = e.message
                writePhase = SheetWritePhase.Error
            } finally {
                writeProgress = null
                WidgetRefresh.updateAll(context)
            }
            // Историю отправляем отдельным запросом уже после записи и в
            // фоне: скрипт переписывает всю вкладку `history`, и в запросе
            // записи это заметно удлиняло ожидание.
            if (writePhase == SheetWritePhase.Done) {
                syncSharedHistory(immediately = true)
                scheduleWriteAutoDismiss()
            }
        }
    }

    /** Останавливает запись: уже закрытые записи остаются закрытыми. */
    fun stopSheetWrite() {
        writeJob?.cancel()
        writeJob = null
        writePhase = SheetWritePhase.Idle
        writeProgress = null
    }

    fun dismissWriteResult() {
        writeAutoDismissJob?.cancel()
        writeAutoDismissJob = null
        writePhase = SheetWritePhase.Idle
        writeProgress = null
        writeOutcome = null
        writeError = null
    }

    /**
     * Полный успех: все адреса записаны или уже стояли в таблице, ни одна
     * запись не потерялась, ошибок нет. Дубли и пропущенные звонки —
     * штатная часть списка, автозакрытию не мешают.
     */
    private fun SheetWriteOutcome.isFullySuccessful(): Boolean =
        total > 0 && errors.isEmpty() && notConfirmed.isEmpty()

    /**
     * Закрывает итог сам, чтобы оператору не нужен был лишний клик.
     * При ошибке или непотверждённых адресах окно остаётся: его надо прочитать.
     */
    private fun scheduleWriteAutoDismiss() {
        val outcome = writeOutcome ?: return
        if (!outcome.isFullySuccessful()) return
        writeAutoDismissJob = viewModelScope.launch {
            delay(WRITE_AUTO_DISMISS_DELAY_MS)
            if (writePhase == SheetWritePhase.Done) dismissWriteResult()
        }
    }

    private fun showOutcome(outcome: SheetCheckOutcome) {
        val context = getApplication<Application>()
        sheetMessage = context.getString(
            R.string.sheet_result,
            outcome.tabsChecked.joinToString(", ").ifEmpty { "—" },
            outcome.rowsRead,
            outcome.closedCount,
        )
        sheetBottleMismatchCount = outcome.exactWithBottleMismatch.size
        sheetAmbiguous = outcome.ambiguous
        sheetHint = when {
            outcome.recordsWithAddress == 0 -> context.getString(R.string.sheet_no_address)
            outcome.closedCount == 0 && outcome.ambiguous.isEmpty() ->
                context.getString(R.string.sheet_no_match)

            else -> null
        }
        sheetPhase = SheetCheckPhase.Done
        Log.i(
            TAG,
            "Проверка таблицы: вкладки=${outcome.tabsChecked}, адресов=${outcome.rowsRead}, " +
                "записей с адресом=${outcome.recordsWithAddress}, закрыто=${outcome.closedCount}, " +
                "неполных=${outcome.ambiguous.size}",
        )
    }

    private fun fail(@StringRes messageRes: Int, detail: String? = null) {
        val base = getApplication<Application>().getString(messageRes)
        sheetMessage = if (detail.isNullOrBlank()) base else "$base ($detail)"
        sheetAmbiguous = emptyList()
        sheetBottleMismatchCount = 0
        sheetHint = null
        sheetPhase = SheetCheckPhase.Error
        sheetTabs = emptyList()
    }

    private companion object {
        const val TAG = "SheetCheck"

        /** Пауза перед отправкой в общую историю: склеивает отметки подряд. */
        const val HISTORY_SYNC_DELAY_MS = 1_500L

        /** Задержка перед автозакрытием итога успешной отправки. */
        const val WRITE_AUTO_DISMISS_DELAY_MS = 2_000L
    }
}
