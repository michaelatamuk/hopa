package com.hopa.sidecar.turn

import com.hopa.contracts.model.ModelReply
import com.hopa.contracts.model.ModelPort
import com.hopa.contracts.model.ModelRequest
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ModelProberTest {
    private class FakeModel(
        private val reply: String = "",
        private val failure: Exception? = null,
    ) : ModelPort {
        override suspend fun complete(request: ModelRequest): ModelReply {
            failure?.let { throw it }
            return ModelReply(reply)
        }
    }

    @Test
    fun a_reply_is_ok_and_timed() = runBlocking {
        var now = 0L
        val prober = ModelProber(FakeModel("OK")) {
            val value = now
            now += 5
            value
        }

        val probe = prober.probe()

        assertTrue(probe.ok)
        assertEquals("OK", probe.text)
        assertNull(probe.error)
        assertEquals(5, probe.millis)
    }

    @Test
    fun a_failure_is_reported_not_thrown() = runBlocking {
        val probe = ModelProber(FakeModel(failure = IOException("no key"))).probe()

        assertFalse(probe.ok)
        assertEquals("no key", probe.error)
    }
}
