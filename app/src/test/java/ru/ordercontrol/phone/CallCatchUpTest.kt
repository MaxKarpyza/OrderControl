package ru.ordercontrol.phone

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.ordercontrol.data.CallRepository
import ru.ordercontrol.data.FakeAddressLookup
import ru.ordercontrol.data.FakeBlacklistDao
import ru.ordercontrol.data.FakeCallRecordDao
import ru.ordercontrol.data.FakeContactLookup
import ru.ordercontrol.data.FakeScheduleProvider

class CallCatchUpTest {

    private val callDao = FakeCallRecordDao()
    private val callLog = FakeCallLogSource()
    private val repository = CallRepository(
        callDao = callDao,
        blacklistDao = FakeBlacklistDao(),
        settings = FakeScheduleProvider(),
        contacts = FakeContactLookup(),
        addressBase = FakeAddressLookup(),
    )

    private val callAt = 1_793_098_800_000L

    @Test
    fun `existing record is not restored twice`() = runTest {
        val entryId = callLog.add("+79991234567", date = callAt)
        repository.registerIncoming(
            numberRaw = "+79991234567",
            answered = true,
            incomingAt = callAt,
            callLogId = entryId,
        )

        // Восстановление не должно создать вторую запись.
        val same = callLog.latestIncomingSince(callAt - 1000).first()
        assertTrue(repository.isCallLogIdKnown(same.id))
    }

    @Test
    fun `record without callLogId is recognised by number and time`() = runTest {
        // Запись создана сразу после звонка, журнал отстал.
        repository.registerIncoming(
            numberRaw = "+79991234567",
            answered = true,
            incomingAt = callAt,
            callLogId = null,
        )

        assertTrue(repository.hasRecordNear("+79991234567", callAt, 120_000))
        assertEquals(1, callDao.all().size)
    }

    @Test
    fun `processed record is still recognised`() = runTest {
        val id = repository.registerIncoming(
            numberRaw = "+79991234567",
            answered = true,
            incomingAt = callAt,
            callLogId = null,
        )!!
        repository.markAllProcessed()

        assertTrue(callDao.byId(id)!!.isProcessed)
        assertTrue(repository.hasRecordNear("+79991234567", callAt, 120_000))
    }

    @Test
    fun `different call is not confused with an existing one`() = runTest {
        repository.registerIncoming(
            numberRaw = "+79991234567",
            answered = true,
            incomingAt = callAt,
            callLogId = null,
        )

        assertTrue(!repository.hasRecordNear("+79991234567", callAt + 30 * 60_000, 120_000))
    }

    @Test
    fun `sync fills hidden call from its own entry and keeps previous processed call`() = runTest {
        val now = System.currentTimeMillis()
        val t1 = now - 5 * 60_000
        val entry1 = callLog.add("+79991111111", date = t1 + 2_000)
        val first = repository.registerIncoming(
            numberRaw = "+79991111111",
            answered = true,
            incomingAt = t1,
            callLogId = null,
        )!!
        repository.markAllProcessed()
        // Второй звонок без номера; его строки в журнале на момент создания ещё нет.
        val second = repository.registerIncoming(
            numberRaw = null,
            answered = true,
            incomingAt = t1 + 2_500,
            callLogId = null,
        )!!
        val entry2 = callLog.add("+79992222222", date = t1 + 6_000)

        CallSync.syncWith(callLog, repository)

        val firstRecord = callDao.byId(first)!!
        val secondRecord = callDao.byId(second)!!
        assertEquals(entry1, firstRecord.callLogId)
        assertEquals(entry2, secondRecord.callLogId)
        assertEquals("+79992222222", secondRecord.phoneNormalized)
    }

    @Test
    fun `sync does not give previous call's entry to a hidden call`() = runTest {
        val now = System.currentTimeMillis()
        val t1 = now - 5 * 60_000
        val entry1 = callLog.add("+79991111111", date = t1 + 1_000)
        val first = repository.registerIncoming(
            numberRaw = "+79991111111",
            answered = true,
            incomingAt = t1,
            callLogId = null,
        )!!
        val second = repository.registerIncoming(
            numberRaw = null,
            answered = true,
            incomingAt = t1 + 2_500,
            callLogId = null,
        )!!

        CallSync.syncWith(callLog, repository)

        val firstRecord = callDao.byId(first)!!
        assertEquals(entry1, firstRecord.callLogId)
        assertEquals("+79991111111", firstRecord.phoneNormalized)
        val secondRecord = callDao.byId(second)!!
        assertTrue(secondRecord.phoneNormalized == null)
        assertTrue(secondRecord.callLogId == null)
    }

    @Test
    fun `запись новее двух минут пропускается catchUp`() = runTest {
        // Свежий звонок ещё пишется финализатором ресивера — восстановление
        // не должно создавать по нему дубль.
        val now = System.currentTimeMillis()
        callLog.add("+79991234567", date = now - 60_000)
        callLog.add("+79001112233", date = now - 10 * 60_000)

        val added = CallSync.catchUp(callLog, calls = repository)

        assertEquals(1, added)
        assertEquals("+79001112233", callDao.all().single().phoneNormalized)
    }
}
