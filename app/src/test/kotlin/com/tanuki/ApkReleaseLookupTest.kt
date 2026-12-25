package com.tanuki

import com.tanuki.update.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ApkReleaseLookupTest {
    private val self = AppInstallIdentity("com.tanuki.modern.workspacecheck","0.1.38",43,26,setOf("a".repeat(64)))
    private val root = "https://github.com/leezzou/tanuki/releases"
    private fun manifest(name: String="0.1.39", code:Int=44, pkg:String=self.packageName, cert:String=self.signers.single()) =
        """{"schemaVersion":1,"packages":[{"packageName":"$pkg","versionName":"$name","versionCode":$code,"minSdk":26,"assetName":"Douya-$name.apk","sha256":"${"b".repeat(64)}","bytes":32,"certificateSha256":"$cert"}]}"""
    private fun atom(vararg tags: String) =
        """<feed xmlns="http://www.w3.org/2005/Atom">""" + tags.joinToString("") {
            """<entry><link rel="alternate" href="$root/tag/$it"/><content>&lt;a href="$root/tag/v9.8.7"&gt;</content></entry>"""
        } + "</feed>"

    @Test fun 一次正常检查只读订阅和最新匹配清单() {
        for (code in listOf(43,44)) {
            val calls = mutableListOf<String>()
            val result = ApkReleaseLookup.lookup(self.copy(versionCode=code.toLong()),34,true) {
                calls += it
                if (it.endsWith(".atom")) ReleaseDocument(atom(*(39 downTo 30).map { v -> "v0.1.$v" }.toTypedArray()))
                else ReleaseDocument(manifest())
            }
            assertEquals(listOf("$root.atom","$root/download/v0.1.39/app-update.json"), calls)
            assertEquals(if (code == 43) 44L else null, result?.versionCode)
        }
    }

    @Test fun 不相信说明里的链接且仅在缺附件或异渠道时找下一份() {
        val tags = listOf("v0.1.41","v0.1.40","v0.1.39","v0.1.38")
        val feed = atom(*tags.toTypedArray())
        assertEquals(tags,AppReleaseManifest.releaseTags(feed))
        val calls = mutableListOf<String>()
        val result = ApkReleaseLookup.lookup(self,34,true) {
            calls += it
            when {
                it.endsWith(".atom") -> ReleaseDocument(feed)
                "v0.1.41" in it -> throw UpdateHttpError(404)
                "v0.1.40" in it -> ReleaseDocument(manifest("0.1.40",45,"another.app"))
                else -> ReleaseDocument(manifest())
            }
        }
        assertEquals(4,calls.size)
        assertEquals(44L,result?.versionCode)
    }

    @Test fun 正式包只查稳定渠道且要求本仓库跳转地址() {
        val calls = mutableListOf<String>()
        val result = ApkReleaseLookup.lookup(self,34,false) {
            calls += it
            ReleaseDocument(manifest(),"v0.1.39")
        }
        assertEquals(listOf("$root/latest/download/app-update.json"),calls)
        assertNotNull(result)
        assertThrows(Exception::class.java) {
            ApkReleaseLookup.lookup(self,34,false) { ReleaseDocument(manifest()) }
        }
    }

    @Test fun 同名更高版本号仍可更新而证书不符或响应失败不报最新() {
        assertEquals(49L,ApkReleaseLookup.lookup(self,34,false) { ReleaseDocument(manifest(self.versionName,49),"v0.1.38") }?.versionCode)
        assertThrows(Exception::class.java) {
            ApkReleaseLookup.lookup(self,34,false) { ReleaseDocument(manifest(cert="c".repeat(64)),"v0.1.39") }
        }
        assertThrows(UpdateHttpError::class.java) {
            ApkReleaseLookup.lookup(self,34,true) { throw UpdateHttpError(503) }
        }
    }

    @Test fun 有效候选断网仍可下载且覆盖安装或更换签名后立即消点() {
        val asset = AppReleaseManifest.selectDirect(JSONObject(manifest()),"v0.1.39",self,34)!!
        val snapshot = ApkReleaseLookup.success(self,asset,200,ApkUpdateCheckState())
        val failed = BackgroundUpdateChecks.apkFailure(snapshot,self.versionName,self.versionCode,300,"检查未完成")
        val wire = BackgroundUpdateChecks.encodeApk(failed)
        fun read(id:AppInstallIdentity, source:String=wire) = ApkReleaseLookup.restore(BackgroundUpdateChecks.decodeApk(source),id,34)
        assertEquals(asset,read(self).candidate)
        assertTrue(read(self).available)
        assertFalse(read(self.copy(versionCode=44)).available)
        assertNull(read(self.copy(versionCode=44)).candidate)
        assertFalse(read(self.copy(signers=setOf("c".repeat(64)))).available)
        assertFalse(read(self,wire.replace("github.com","invalid.test")).available)
        assertNull(ApkReleaseLookup.success(self,null,400,failed).candidate)
    }

    @Test fun 两分钟前台缓存失败短退避与手动刷新() {
        val now = 1234567L
        val current = ApkUpdateCheckState(status=UpdateCheckStatus.SUCCEEDED,lastCheckedAt=now)
        assertFalse(ApkReleaseLookup.due(current,now+119999,false))
        assertTrue(ApkReleaseLookup.due(current,now+120000,false))
        assertTrue(ApkReleaseLookup.due(current,now+10,true))
        assertTrue(ApkReleaseLookup.due(current,now-1,false))
        val failed = current.copy(status=UpdateCheckStatus.FAILED)
        assertFalse(ApkReleaseLookup.due(failed,now+1,false))
        assertTrue(ApkReleaseLookup.due(failed,now+60000,false))
    }

    @Test fun 前台后台与手动同时刷新只发一次实际请求() = runBlocking {
        var queries = 0
        val single = ApkRefresh(this)
        val release = CompletableDeferred<Unit>()
        val jobs = List(8) { async(start=CoroutineStart.UNDISPATCHED) {
            single.run { queries++;release.await();ApkUpdateCheckState(latestCode=44) }
        } }
        yield()
        release.complete(Unit)
        assertTrue(jobs.awaitAll().all { it.latestCode == 44L })
        assertEquals(1,queries)
        single.run { queries++;ApkUpdateCheckState() }
        assertEquals(2,queries)
    }
}
