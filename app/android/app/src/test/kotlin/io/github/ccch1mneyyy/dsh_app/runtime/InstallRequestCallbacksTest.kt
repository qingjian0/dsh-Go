package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.*
import org.junit.Test

class InstallRequestCallbacksTest {
    @Test fun matchingRequestsShareTheSameCompletion() {
        val requests = InstallRequestCallbacks()
        val results = mutableListOf<String?>()
        requests.begin(false) { results += it?.message }
        assertNull(requests.join(false) { results += it?.message })
        val callbacks = requests.finish()
        assertEquals(2, callbacks.size)
        callbacks.forEach { it(null) }
        assertEquals(listOf(null, null), results)
    }

    @Test fun conflictingKeepPolicyIsRejectedWithoutJoining() {
        val requests = InstallRequestCallbacks()
        requests.begin(false) {}
        val error = requests.join(true) { fail("conflicting request must not join") }
        assertTrue(error is IllegalStateException)
        assertTrue(error!!.message!!.contains("different keep-data policy"))
        assertEquals(1, requests.finish().size)
    }

    @Test fun missingActiveRequestFailsClosed() {
        val requests = InstallRequestCallbacks()
        assertTrue(requests.join(false) {} is IllegalStateException)
    }

    @Test fun finishResetsTheCoordinatorForTheNextInstall() {
        val requests = InstallRequestCallbacks()
        requests.begin(false) {}
        requests.finish()
        requests.begin(true) {}
        assertNull(requests.join(true) {})
        assertEquals(2, requests.finish().size)
    }
}
