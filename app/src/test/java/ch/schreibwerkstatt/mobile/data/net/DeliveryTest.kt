package ch.schreibwerkstatt.mobile.data.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Eine Status-Regel für alle drei Offline-Queues. */
class DeliveryTest {
    @Test fun `status decides what happens to a queued entry`() {
        val expected = mapOf(
            200 to Delivery.ACCEPTED, 201 to Delivery.ACCEPTED, 204 to Delivery.ACCEPTED,
            401 to Delivery.UNAUTHORIZED,
            429 to Delivery.THROTTLED,
            408 to Delivery.RETRY_LATER, 500 to Delivery.RETRY_LATER, 503 to Delivery.RETRY_LATER,
            400 to Delivery.REJECTED, 403 to Delivery.REJECTED, 404 to Delivery.REJECTED,
            409 to Delivery.REJECTED, 423 to Delivery.REJECTED,
        )
        expected.forEach { (status, delivery) -> assertEquals("HTTP $status", delivery, Delivery.of(status)) }
    }

    @Test fun `only throttling and server trouble are transient`() {
        assertTrue(Delivery.THROTTLED.transient && Delivery.RETRY_LATER.transient)
        assertFalse(Delivery.REJECTED.transient || Delivery.UNAUTHORIZED.transient || Delivery.ACCEPTED.transient)
    }
}
