package com.tanuki.agents

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProjectRulesTest {
    private fun request(
        path: Any = "main.py",
        text: Any = "print('好')",
        project: String = "示例 (2)",
        name: String = "workspace_write",
        method: String = "create",
    ) = ProjectRules.parse(name, method, JSONObject().put("path", path).put("text", text), project)

    @Test fun proposalRequiresAnExactVersionAndOnlyFullText() {
        fun parse(params: JSONObject, method: String = "propose_edit") =
            ProjectRules.parse("workspace_write", method, params, "approved")
        val version = "0123456789abcdef".repeat(2)
        val proposal = JSONObject().put("path","src/main.py").put("text","你好\n")
        assertNull(parse(proposal))
        for (bad in listOf("a".repeat(31),version.uppercase(),"g".repeat(32),true,13,JSONObject.NULL)) {
            assertNull(parse(proposal.put("expectedVersion",bad)))
        }
        val approved = parse(proposal.put("expectedVersion",version))!!
        assertEquals("你好\n",approved.text)
        assertEquals(7,approved.bytes)
        assertNull(parse(proposal,"create"))
        assertNull(parse(proposal,"apply"))
        assertNull(parse(proposal,"commit"))
        assertNull(parse(proposal.put("original","caller")))
        proposal.remove("original")
        assertNull(parse(proposal.put("text","🌱".repeat(4097))))
        assertEquals(16384,parse(proposal.put("text","🌱".repeat(4096)))!!.bytes)
        assertNull(parse(proposal.put("path","../file")))
        assertNull(parse(proposal.put("path",".ssh/file")))
        assertNull(parse(proposal.put("path","")))
        proposal.put("expectedVersion","b".repeat(32))
        assertEquals(version,approved.expectedVersion)
        assertEquals("src/main.py",approved.path)
    }

    @Test fun authorizationUsesAnExactCopyAndByteCount() {
        val params = JSONObject().put("path", "src/main.py").put("text", "好\n")
        val call = ProjectRules.parse("workspace_write", "create", params, "项目")!!
        params.put("path", "elsewhere").put("text", "changed")
        assertEquals(ProjectRequest("项目", "create", "src/main.py", "好\n", 4), call)
        assertEquals(16384, request(text = "a".repeat(16384))!!.bytes)
        assertNull(request(text = "a".repeat(16385)))
        assertNull(request(text = "好".repeat(6000)))
        assertNotNull(request(path = "lib/文件名.ts"))
    }

    @Test fun refusesUntrustedProjectOrPath() {
        for (part in listOf("", ".", "..", " ", "\\", "a:b", "/root", "a//b", "a/", "note ", " x", "a\tb",
            "a\nb", "foo\u0000.txt", "x\u202Ecod.exe", "a\u200bb", "a\uD800b", "a".repeat(151),
            "里".repeat(51), "ａ.txt", "c%2Fmain", "🟢／foo", "src/../private", "a/./b", "a/ b")) {
            assertNull(part, request(path = part))
            assertNull(part, request(project = part))
        }
        assertNotNull(request(path = "a/".repeat(11) + "main.ts"))
        assertNull(request(path = "a/".repeat(12) + "main.ts"))
        assertNull(request(project = "inside/out"))
        assertNull(request(project = "workspace\u200d"))
    }

    @Test fun keepsRecognizedKeysAndMetadataOutOfListsAndRequests() {
        for (name in listOf(".env.dev", ".aws", ".ssh", ".git", ".npmrc", ".agents", ".DOUYA", "secrets",
            "ssh", "credentials.json", "OAuthToken", "accounts", "cookies.txt", "private.pem", "id_ed25519",
            "id_rsa.pub", "signing.KEY", "google-services.json", "local.properties", "debug.keystore",
            "login.p12", "keystore.jks", "auth.json", "api-keys", "service-account.json", "token",
            "gradle.properties", "github-token.json", "db.sqlite3", "Vault", "refreshToken", "PASSWORDS")) {
            assertFalse(name, ProjectRules.visible(name))
            assertNull(name, request(project = name))
            assertNull(name, request(path = "ordinary/$name/file.txt"))
        }
    }

    @Test fun rejectsHiddenControlCharactersAndBadTypes() {
        for (text in listOf("\u0000", "\u202eabc", "\u2066", "\u001b[31m", "foo\rbar", "\uDB40\uDC01", "a\uD800",
            JSONObject.NULL, 7, true, JSONObject())) assertNull(request(text = text))
        assertNotNull(request(text = "你好 👋\n\tprintln(\"OK\")\n"))
        assertNotNull(request(text = "a\r\nb"))
        assertNull(request(path = JSONObject.NULL))
        assertNull(request(path = 10))
        assertNull(request(name = "workspace_read"))
        assertNull(request(method = "read"))
        assertNull(request(method = "update"))
        assertNull(request(method = "replace"))
    }

    @Test fun rejectsUnknownKeysAndOnlyListsAtTheRoot() {
        fun get(method: String, params: JSONObject) = ProjectRules.parse("workspace_read", method, params, "p")
        val root = JSONObject().put("path", "")
        assertEquals(ProjectRequest("p", "list", "", null, 0), get("list", root))
        assertNull(get("read", root))
        val path = JSONObject().put("path", "src")
        assertNotNull(get("read", path))
        assertNull(get("list", path.put("project", "other")))
        assertNull(get("read", JSONObject().put("path", "src").put("text", "unsafe")))
        assertNull(get("read", JSONObject()))
    }
}
