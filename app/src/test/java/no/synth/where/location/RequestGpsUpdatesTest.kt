package no.synth.where.location

import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class RequestGpsUpdatesTest {

    private val manager = ApplicationProvider.getApplicationContext<Context>()
        .getSystemService(LocationManager::class.java)
    private val received = mutableListOf<Location>()
    private val listener = LocationListener { received += it }

    private fun fix(provider: String) = Location(provider).apply { latitude = 60.0; longitude = 10.0 }

    @Test
    fun deliversGpsFixesOnly() {
        assertTrue(manager.requestGpsUpdates(2000L, 1f, listener))
        shadowOf(manager).simulateLocation(fix(LocationManager.GPS_PROVIDER))
        shadowOf(manager).simulateLocation(fix(LocationManager.NETWORK_PROVIDER))
        ShadowLooper.idleMainLooper()
        assertEquals(listOf(LocationManager.GPS_PROVIDER), received.map { it.provider })
    }

    @Test
    fun noGpsProviderRequestsNothing() {
        shadowOf(manager).removeProvider(LocationManager.GPS_PROVIDER)
        assertFalse(manager.requestGpsUpdates(2000L, 1f, listener))
        assertTrue(shadowOf(manager).getLocationUpdateListeners().isEmpty())
    }
}
