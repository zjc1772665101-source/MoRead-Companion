package com.mozhi.reader.core.update

import android.app.Application
import android.content.Context
import com.mozhi.reader.BuildConfig
import io.mockk.*
import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment
import kotlinx.serialization.json.Json
import kotlinx.serialization.builtins.ListSerializer

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class)
class CompanionAppUpdateTest {
    @Test fun checksOwnForkRejectsUpstreamAndReportsPrereleasesAndErrors() = runTest {
        var offline=false
        var payload="[]"
        val requests=mutableListOf<String>()
        val cacheHeaders=mutableListOf<String?>()
        val client=OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request().url.toString()
            cacheHeaders += chain.request().header("Cache-Control")
            if (offline) throw IOException("offline fixture")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(payload.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val preferences=mockk<UpdatePreferencesStore>()
        coEvery { preferences.markChecked(any()) } just Runs
        val repo=AppUpdateRepository(RuntimeEnvironment.getApplication(),client,preferences)
        val codec=Json { encodeDefaults=true }
        fun fixture(tag:String, code:Long, draft:Boolean=false, pre:Boolean=true, origin:String="zjc1772665101-source/MoRead-Companion") : GitHubRelease {
            val name="MoRead-Companion-"+tag.removePrefix("v")+"-vc"+code+".apk"
            return GitHubRelease(tagName=tag,draft=draft,prerelease=pre,
                assets=listOf(GitHubAsset(name,"https://github.com/"+origin+"/releases/download/"+tag+"/"+name,99)))
        }
        fun releases(vararg value:GitHubRelease):String=codec.encodeToString(ListSerializer(GitHubRelease.serializer()),value.toList())
        // Higher-numbered upstream and draft records are not valid updates.
        payload=releases(fixture("v90.0.0",900,origin="ovo066/MoRead"),fixture("v99.0.0",999,draft=true))
        repo.check(force=true)
        assertTrue(repo.state.value.noReleases)
        assertNull(repo.state.value.available)
        assertTrue(requests.all { it == "https://api.github.com/repos/zjc1772665101-source/MoRead-Companion/releases?per_page=20" })
        // This exact prerelease is visible as latest, not offered as a reinstall.
        payload=releases(fixture("v"+BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong()))
        repo.check(force=true)
        assertTrue(repo.state.value.upToDate)
        assertTrue(repo.state.value.latestRelease!!.isPrerelease)
        assertNull(repo.state.value.available)
        // New version and code are both required; the label preserves GitHub's prerelease bit.
        payload=releases(fixture("v9.0.0-companion.1",901),
            fixture("v99.0.0",1),fixture("v100.0.0",999,draft=true))
        repo.check(force=true)
        assertEquals("v9.0.0-companion.1",repo.state.value.available?.tag)
        assertTrue(repo.state.value.available!!.isPrerelease)
        payload=releases(fixture("v9.0.0",902,pre=false))
        repo.check(force=true)
        assertFalse(repo.state.value.available!!.isPrerelease)
        assertTrue(cacheHeaders.all { it == "no-cache" })
        // Even with a newer cached candidate, forcing a recheck advances directly to the newest release.
        payload=releases(fixture("v9.0.0",902,pre=false), fixture("v9.1.0-companion.1",905), fixture("v9.2.0-companion.1",906))
        repo.check(force=true)
        assertEquals("v9.2.0-companion.1",repo.state.value.available?.tag)
        offline=true
        repo.check(force=true)
        assertNotNull(repo.state.value.error)
        assertNull(repo.state.value.available)
        assertFalse(repo.state.value.noReleases)
        assertFalse(repo.state.value.upToDate)
    }

    @Test fun companionUpdaterRestrictsAssetNameAndRepositoryPath() {
        val tag="v1.7.0-companion.2"
        val name="MoRead-Companion-1.7.0-companion.2-vc91.apk"
        val good="https://github.com/zjc1772665101-source/MoRead-Companion/releases/download/"+tag+"/"+name
        assertEquals(91L,isCompanionAsset(tag,name,good))
        assertNull(isCompanionAsset(tag,name,good.replace("zjc1772665101-source/MoRead-Companion","ovo066/MoRead")))
        assertNull(isCompanionAsset(tag,"any.apk",good))
        assertNull(isCompanionAsset(tag,name,good+"?redirect=1"))
        assertTrue(compareVersionNames("v1.7.0-companion.10", "1.7.0-companion.2")>0)
        assertTrue(compareVersionNames("v1.7.0", "1.7.0-companion.2")>0)
        val release=UpdateRelease(tag,"test","",good,name,99,"",true,91)
        assertTrue(companionArchiveVersionMatches(release,"1.7.0-companion.2",91))
        assertFalse(companionArchiveVersionMatches(release,"1.7.0-companion.1",91))
        assertFalse(companionArchiveVersionMatches(release,"1.7.0-companion.2",90))
    }
}
