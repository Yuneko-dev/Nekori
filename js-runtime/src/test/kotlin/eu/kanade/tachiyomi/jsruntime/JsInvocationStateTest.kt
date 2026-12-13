package eu.kanade.tachiyomi.jsruntime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JsInvocationStateTest {
    @Test
    fun `cancellation before send suppresses invoke and control`() {
        val events = mutableListOf<Boolean>()
        val state = JsInvocationState(emit = { events.add(it) })
        state.cancel()
        assertFalse(state.send { true })
        assertEquals(emptyList<Boolean>(), events)
    }

    @Test
    fun `inactive continuation is checked at actual emission`() {
        val events = mutableListOf<Boolean>()
        val state = JsInvocationState(emit = { events.add(it) })
        assertFalse(state.send { false })
        state.cancel()
        assertEquals(emptyList<Boolean>(), events)
    }

    @Test
    fun `sent invocation emits exactly one later control`() {
        val events = mutableListOf<Boolean>()
        val state = JsInvocationState(emit = { events.add(it) })
        assertTrue(state.send { true })
        state.cancel()
        state.cancel()
        assertFalse(state.send { true })
        assertEquals(listOf(false, true), events)
    }

    @Test
    fun `reentrant cancellation is deferred until invoke enqueue returns`() {
        val events = mutableListOf<String>()
        lateinit var state: JsInvocationState
        state = JsInvocationState(emit = { cancel ->
            if (cancel) {
                events.add("cancel")
            } else {
                events.add("invoke-start")
                state.cancel()
                state.cancel()
                events.add("invoke-end")
            }
        })
        state.send { true }
        assertEquals(listOf("invoke-start", "invoke-end", "cancel"), events)
    }

    @Test
    fun `completed waiter does not emit cancellation`() {
        val events = mutableListOf<Boolean>()
        val state = JsInvocationState(emit = { events.add(it) })
        state.send { true }
        state.complete()
        state.cancel()
        assertEquals(listOf(false), events)
    }

    @Test
    fun `reentrant completion also prevents late control`() {
        val events = mutableListOf<Boolean>()
        lateinit var state: JsInvocationState
        state = JsInvocationState(emit = { cancel ->
            events.add(cancel)
            state.complete()
        })
        state.send { true }
        state.cancel()
        assertEquals(listOf(false), events)
    }

    @Test
    fun `a failed invoke is never replayed`() {
        var attempts = 0
        val state = JsInvocationState(emit = {
            attempts++
            error("enqueue unavailable")
        })
        assertThrows(IllegalStateException::class.java) { state.send { true } }
        assertFalse(state.send { true })
        state.cancel()
        assertEquals(1, attempts)
    }

    @Test
    fun `control failure is observed once without throwing from cancellation`() {
        var failures = 0
        val state = JsInvocationState(
            emit = { if (it) error("invalidated emitter") },
            onCancelFailure = { failures++ },
        )
        state.send { true }
        state.cancel()
        state.cancel()
        assertEquals(1, failures)
    }

    @Test
    fun `one invocation cannot cancel concurrent work`() {
        val a = mutableListOf<Boolean>()
        val b = mutableListOf<Boolean>()
        val first = JsInvocationState(emit = { a.add(it) })
        val second = JsInvocationState(emit = { b.add(it) })
        first.send { true }
        second.send { true }
        first.cancel()
        second.complete()
        assertEquals(listOf(false, true), a)
        assertEquals(listOf(false), b)
    }
}
