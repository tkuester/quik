package dev.octoshrimpy.quik.worker

import org.junit.Assert.assertSame
import org.junit.Test

// the receive workers' own tests cover what the factory sets on them
class InjectionWorkerFactoryTest {

    private val fixture = ReceiveWorkerFixture()

    @Test
    fun setsScheduledMessagesOfHousekeepingWorker() = assertSame(
        fixture.scheduledMessageRepo,
        fixture.createWorker<HousekeepingWorker>().scheduledMessageRepository
    )

}
