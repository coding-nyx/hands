package app.hermes.hands

import android.app.Application
import app.hermes.hands.engine.InstallFailure
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppSourceResolverTest {
    @Test fun resolvesFdroidSuggestedVersionAndSha256() {
        val sha = "a".repeat(64)
        val resolver = AppSourceResolver(
            fetchJson = { url ->
                assertEquals("https://f-droid.org/api/v1/packages/org.videolan.vlc", url)
                JSONObject()
                    .put("packageName", "org.videolan.vlc")
                    .put("suggestedVersionCode", 13050408L)
                    .put(
                        "packages",
                        JSONArray().put(
                            JSONObject()
                                .put("versionCode", 13050408L)
                                .put("versionName", "3.5.4")
                                .put("hash", sha),
                        ),
                    )
            },
        )
        val resolved = resolver.resolveFdroid("org.videolan.vlc")
        assertEquals("https://f-droid.org/repo/org.videolan.vlc_13050408.apk", resolved.url)
        assertEquals(sha, resolved.expectedSha256)
        assertEquals("fdroid", resolved.source)
        assertEquals("3.5.4", resolved.resolvedVersion)
    }

    @Test fun resolvesGithubReleasePreferringDeviceAbiOverOtherAbisAndDebug() {
        val resolver = AppSourceResolver(
            fetchJson = { url ->
                assertEquals("https://api.github.com/repos/example/app/releases/latest", url)
                JSONObject()
                    .put("tag_name", "v2.0.0")
                    .put(
                        "assets",
                        JSONArray()
                            .put(JSONObject().put("name", "app-x86_64-release.apk").put("browser_download_url", "https://example.com/x86_64.apk"))
                            .put(JSONObject().put("name", "app-arm64-v8a-debug.apk").put("browser_download_url", "https://example.com/debug.apk"))
                            .put(JSONObject().put("name", "app-arm64-v8a-release.apk").put("browser_download_url", "https://example.com/arm64.apk"))
                            .put(JSONObject().put("name", "app-universal-release.apk").put("browser_download_url", "https://example.com/universal.apk"))
                            .put(JSONObject().put("name", "checksums.txt").put("browser_download_url", "https://example.com/checksums.txt")),
                    )
            },
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
        )
        val resolved = resolver.resolveGithubRelease("example/app")
        assertEquals("https://example.com/arm64.apk", resolved.url)
        assertEquals("app-arm64-v8a-release.apk", resolved.filename)
        assertEquals("v2.0.0", resolved.resolvedVersion)
        assertEquals("github", resolved.source)
    }

    @Test fun resolvesGithubReleaseRespectingExplicitAssetPattern() {
        val resolver = AppSourceResolver(
            fetchJson = {
                JSONObject()
                    .put("tag_name", "v1.0")
                    .put(
                        "assets",
                        JSONArray()
                            .put(JSONObject().put("name", "app-arm64-v8a.apk").put("browser_download_url", "https://example.com/arm64.apk"))
                            .put(JSONObject().put("name", "app-foss-universal.apk").put("browser_download_url", "https://example.com/foss.apk")),
                    )
            },
            supportedAbis = listOf("arm64-v8a"),
        )
        val resolved = resolver.resolveGithubRelease("example/app", releaseTag = "v1.0", assetPattern = "*foss*")
        assertEquals("https://example.com/foss.apk", resolved.url)
    }

    @Test fun invalidRepoOrPackageFailsWithInvalidArguments() {
        val resolver = AppSourceResolver(fetchJson = { throw AssertionError("should not fetch") })
        val badRepo = runCatching { resolver.resolveGithubRelease("not-a-repo") }.exceptionOrNull() as InstallFailure
        assertEquals("invalid_arguments", badRepo.code)
        val badPkg = runCatching { resolver.resolveFdroid("../etc/passwd") }.exceptionOrNull() as InstallFailure
        assertEquals("invalid_arguments", badPkg.code)
    }
}
