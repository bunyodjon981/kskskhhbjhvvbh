package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.ServiceType
import com.example.data.remote.FirebaseSyncService
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read string from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("ProfilAnaliz", appName)
    }

    @Test
    fun `parseServicesMap parses active packages from Firebase JSON`() {
        val root = JSONObject(
            """
            {
              "like_5": {"id": "like_5", "serviceType": "VIDEO_LIKE", "quantity": 5, "priceSom": 1000, "active": true},
              "like_20": {"id": "like_20", "serviceType": "VIDEO_LIKE", "quantity": 20, "priceSom": 3500, "active": true},
              "hidden_1": {"id": "hidden_1", "serviceType": "FOLLOWERS", "quantity": 50, "priceSom": 9000, "active": false}
            }
            """.trimIndent()
        )
        val parsed = FirebaseSyncService.parseServicesMap(root)
        assertEquals(2, parsed.size)
        assertEquals(ServiceType.VIDEO_LIKE, parsed[0].serviceType)
        assertEquals(5, parsed[0].quantity)
        assertEquals(1000L, parsed[0].priceSom)
        assertEquals(20, parsed[1].quantity)
        assertEquals(3500L, parsed[1].priceSom)
    }
}
