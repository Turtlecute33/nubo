package app.nubo.transfer

import kotlin.test.Test
import kotlin.test.assertEquals

/** The progress of a batch for the floating pill and the notification. */
class SummaryTest {
    private fun file(id: Long, state: Transfer.State, done: Long = 0, size: Long = 100) = Transfer(id, Transfer.Kind.UPLOAD, "f$id", size, done, state)

    @Test
    fun finishedFilesStayInTheProgress() {
        val list = listOf(
            file(1, Transfer.State.DONE, 100), // of an older batch
            file(2, Transfer.State.DONE, 100),
            file(3, Transfer.State.DONE, 100),
            file(4, Transfer.State.RUNNING, 50),
            file(5, Transfer.State.QUEUED),
        )
        val s = Summary.of(list, first = 2)
        assertEquals(2, s.active)
        assertEquals(250, s.done)
        assertEquals(400, s.size)
    }

    @Test
    fun failedFilesAndUnknownSizesDoNotCount() {
        val s = Summary.of(listOf(file(1, Transfer.State.FAILED, 90), file(2, Transfer.State.RUNNING, 40), file(3, Transfer.State.QUEUED, size = -1)), first = 1)
        assertEquals(0.4f, s.progress)
        assertEquals(0f, Summary.of(emptyList(), 1).progress)
    }
}
