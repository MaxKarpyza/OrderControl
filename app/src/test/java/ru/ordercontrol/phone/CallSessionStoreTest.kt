package ru.ordercontrol.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallSessionStoreTest {

    /** Простое хранилище в памяти вместо SharedPreferences. */
    private class MemoryStorage : SessionStorage {
        val map = mutableMapOf<String, String>()

        override fun load(): Map<String, String> = map.toMap()

        override fun apply(changed: Map<String, String?>) {
            changed.forEach { (key, value) ->
                if (value == null) map.remove(key) else map[key] = value
            }
        }
    }

    private val storage = MemoryStorage()
    private var nowMs = 1_000_000L
    private val store = CallSessionStore(storage, now = { nowMs })

    @Test
    fun `RINGING без subscription и OFFHOOK с номером SIM — звонок отвечен`() {
        // Прошивка прислала `subscription` только в OFFHOOK: раньше такой
        // звонок считался исходящим и потом попадал в «пропущенные».
        store.start(subscriptionId = -1, number = "+79990001111", at = nowMs)

        assertTrue(store.markAnswered(subscriptionId = 1))

        val session = store.active().single()
        assertTrue(session.answered)
        assertEquals("+79990001111", session.number)
    }

    @Test
    fun `finish по чужой SIM финализирует только сессию с неизвестной SIM`() {
        // Гудки на одной SIM, IDLE пришёл с номером другой SIM: живой звонок
        // под известной SIM финализировать нельзя.
        store.start(subscriptionId = -1, number = "+79990001111", at = nowMs)
        store.start(subscriptionId = 1, number = "+79990002222", at = nowMs)

        val finished = store.finish(subscriptionId = 2)

        assertEquals(-1, finished.single().subscriptionId)
        val alive = store.active().single()
        assertEquals(1, alive.subscriptionId)
        assertEquals("+79990002222", alive.number)
    }

    @Test
    fun `устаревшая сессия игнорируется и удаляется`() {
        store.start(subscriptionId = 1, number = "+79990003333", at = nowMs)
        nowMs += CallSessionStore.MAX_SESSION_MS + 1

        assertTrue(store.active().isEmpty())
        // Хранилище реально очищено, а не только чтение отфильтровано.
        assertTrue(storage.map.isEmpty())
        // Новый звонок на той же SIM не наследует фантом.
        store.start(subscriptionId = 1, number = "+79990004444", at = nowMs)
        assertEquals(nowMs, store.active().single().startedAt)
    }

    @Test
    fun `второй звонок на той же SIM не затирает отвеченный разговор и не теряется`() {
        store.start(subscriptionId = 1, number = "+79990005555", at = nowMs)
        store.markAnswered(subscriptionId = 1)
        nowMs += 5_000

        store.start(subscriptionId = 1, number = "+79990006666", at = nowMs)

        val sessions = store.active()
        assertEquals(2, sessions.size)
        val first = sessions.single { it.number == "+79990005555" }
        assertTrue(first.answered)
        assertEquals(1_000_000L, first.startedAt)
        val second = sessions.single { it.number == "+79990006666" }
        assertFalse(second.answered)
        assertEquals(nowMs, second.startedAt)
    }

    @Test
    fun `без сессий OFFHOOK считается исходящим`() {
        assertFalse(store.markAnswered(subscriptionId = 1))
    }

    @Test
    fun `звонок на другой SIM не завершает отвеченный звонок первой SIM`() {
        // Разговор на SIM1, в это время зазвонила SIM2: IDLE от SIM1 должен
        // забрать только разговор SIM1.
        store.start(subscriptionId = 1, number = "+79990001111", at = nowMs)
        store.markAnswered(subscriptionId = 1)
        nowMs += 3_000
        store.start(subscriptionId = 2, number = "+79990002222", at = nowMs)

        val finished = store.finish(subscriptionId = 1)

        assertEquals("+79990001111", finished.single().number)
        val remaining = store.active().single()
        assertEquals(2, remaining.subscriptionId)
        assertFalse(remaining.answered)
    }

    @Test
    fun `звонок сразу после предыдущего на той же SIM не теряется`() {
        // Второй RINGING пришёл раньше IDLE первого (короткий промежуток):
        // раньше он молча отбрасывался, и отвеченный второй звонок не записывался.
        store.start(subscriptionId = 1, number = "+79990001111", at = nowMs)
        store.markAnswered(subscriptionId = 1)
        nowMs += 2_000
        store.start(subscriptionId = 1, number = "+79990002222", at = nowMs)

        val firstFinished = store.finish(subscriptionId = 1)
        assertEquals("+79990001111", firstFinished.single().number)

        nowMs += 1_000
        assertTrue(store.markAnswered(subscriptionId = 1))
        val secondFinished = store.finish(subscriptionId = 1)
        assertEquals("+79990002222", secondFinished.single().number)
        assertTrue(secondFinished.single().answered)
        assertTrue(store.active().isEmpty())
    }

    @Test
    fun `повторный RINGING склеивается и не затирает номер`() {
        store.start(subscriptionId = -1, number = "+79990005555", at = nowMs)
        nowMs += 2_000
        store.start(subscriptionId = 1, number = null, at = nowMs)

        val session = store.active().single()
        assertEquals("+79990005555", session.number)
        assertEquals(1, session.subscriptionId)
        assertEquals(1_000_000L, session.startedAt)
    }

    @Test
    fun `разные номера на одной SIM не склеиваются как повтор`() {
        store.start(subscriptionId = 1, number = "+79990005555", at = nowMs)
        nowMs += 2_000
        store.start(subscriptionId = 1, number = "+79990006666", at = nowMs)

        assertEquals(2, store.active().size)
    }

    @Test
    fun `finish без номера SIM завершает отвеченный звонок и не трогает звонящий`() {
        store.start(subscriptionId = 1, number = "+79990001111", at = nowMs)
        store.markAnswered(subscriptionId = 1)
        nowMs += 7_000
        store.start(subscriptionId = 2, number = "+79990002222", at = nowMs)

        val finished = store.finish(subscriptionId = -1)

        assertEquals("+79990001111", finished.single().number)
        val remaining = store.active().single()
        assertEquals("+79990002222", remaining.number)
        assertFalse(remaining.answered)
    }

    @Test
    fun `finish без номера SIM забирает один неотвеченный звонок, а не все`() {
        store.start(subscriptionId = 1, number = null, at = nowMs)
        nowMs += 5_000
        store.start(subscriptionId = 2, number = null, at = nowMs)

        val finished = store.finish(subscriptionId = -1)

        assertEquals(1, finished.size)
        assertEquals(1, finished.single().subscriptionId)
        assertEquals(1, store.active().size)
    }

    @Test
    fun `OFFHOOK отвечает самый свежий звонящий звонок`() {
        store.start(subscriptionId = 1, number = "+79990001111", at = nowMs)
        nowMs += 3_000
        store.start(subscriptionId = 2, number = "+79990002222", at = nowMs)

        assertTrue(store.markAnswered(subscriptionId = -1))

        val answered = store.active().single { it.answered }
        assertEquals("+79990002222", answered.number)
    }

    @Test
    fun `отметка исходящего хранится по SIM и не снимается другим звонком`() {
        store.markOutgoing(1)

        assertFalse(store.clearOutgoing(2))
        assertTrue(store.clearOutgoing(1))
        assertFalse(store.clearOutgoing(1))
    }

    @Test
    fun `исходящий без номера SIM снимается по IDLE с номером SIM`() {
        store.markOutgoing(-1)

        assertTrue(store.clearOutgoing(2))
        assertFalse(store.clearOutgoing(2))
    }

    @Test
    fun `повторный OFFHOOK уже отвеченного звонка не считается исходящим`() {
        store.start(subscriptionId = 1, number = "+79990001111", at = nowMs)
        assertTrue(store.markAnswered(subscriptionId = 1))

        assertTrue(store.markAnswered(subscriptionId = 1))
    }
}
