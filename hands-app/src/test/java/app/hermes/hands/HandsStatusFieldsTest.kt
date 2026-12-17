package app.hermes.hands

import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import app.hermes.hands.engine.ShizukuController
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** /v1/status says which Hands this is and which Companion it needs, so Companion can ask for an update before it breaks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, instrumentedPackages = ["app.hermes.hands"],
    shadows = [HandsStatusFieldsTest.NoCredentials::class, HandsStatusFieldsTest.NoSharedFileGrant::class])
class HandsStatusFieldsTest {
    @Implements(ClientTokens::class, isInAndroidSdk = false)
    class NoCredentials {
        @Implementation fun __constructor__(context: Context) = Unit
        @Implementation fun clients(): List<ClientTokens.Client> = emptyList()
    }

    private fun status(versionName: String?): org.json.JSONObject {
        val ctx = RuntimeEnvironment.getApplication()
        shadowOf(ctx.packageManager).installPackage(PackageInfo().apply { packageName = ctx.packageName; this.versionName = versionName })
        return HandsRuntime(ctx, ShizukuController(ctx)).status().getJSONObject("result")
    }

    @Test fun statusCarriesProtocolMinimumCompanionAndAppVersion() {
        val result = status("2.4.1")
        assertEquals(HandsRuntime.PROTOCOL_VERSION, result.getInt("protocol_version"))
        assertEquals(1, result.getInt("protocol_version"))
        assertEquals(HandsRuntime.MIN_COMPANION_VERSION_CODE, result.getInt("min_companion"))
        assertEquals("2.4.1", result.getString("app_version"))
        val stream = result.getJSONObject("stream")
        assertFalse(stream.getBoolean("streaming"))
        assertEquals("/v1/stream", stream.getString("stream_path"))
    }

    @Test fun anUnknownVersionNameIsLeftOutRatherThanInvented() {
        assertFalse(status(null).has("app_version"))
    }

    // Robolectric has no Android user storage service; this special grant is fixed off, as in HandsPermissionsTest.
    @Implements(android.os.Environment::class)
    class NoSharedFileGrant : org.robolectric.shadows.ShadowEnvironment() {
        companion object { @JvmStatic @Implementation fun isExternalStorageManager() = false }
    }
}
