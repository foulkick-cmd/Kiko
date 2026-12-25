package com.kareem.routerlink

import com.kareem.routerlink.core.*
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import javax.crypto.Cipher

/** A stand-in router that decrypts the login the way the described protocol requires. */
private class FakeRouter(private val password: String, override val secure: Boolean = true) : Transport {
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private var aes = ByteArray(0)
    var expired = false
    var logins = 0
    val calls = ArrayList<String>()
    var lastWrite: JSONObject? = null

    private fun encrypted(plain: String): HttpResult {
        val iv = Crypto.randomBytes(16)
        val body = JSONObject()
            .put("iv", Crypto.b64(iv))
            .put("content", Crypto.b64(Crypto.aesEncrypt(plain.toByteArray(), aes, iv)))
        return HttpResult(200, body.toString())
    }

    private fun open(body: String): JSONObject {
        val o = JSONObject(body)
        return JSONObject(
            Crypto.aesDecrypt(Crypto.unb64(o.getString("content")), aes, Crypto.unb64(o.getString("iv"))).decodeToString()
        )
    }

    override fun clearCookies() {}

    override fun request(method: String, path: String, body: String?, headers: Map<String, String>): HttpResult {
        calls.add("$method $path")
        if (path == "/getRSAPublickKey") {
            val pem = "-----BEGIN PUBLIC KEY-----\n" + Crypto.b64(keys.public.encoded) + "\n-----END PUBLIC KEY-----\n"
            return HttpResult(200, JSONObject().put("RSAPublicKey", pem).put("result", "ZCFG_SUCCESS").toString())
        }
        if (path == "/UserLogin") {
            logins++
            val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, keys.private) }
            aes = Crypto.unb64(rsa.doFinal(Crypto.unb64(JSONObject(body!!).getString("key"))).decodeToString())
            val given = Crypto.unb64(open(body).getString("Input_Passwd")).decodeToString()
            if (given != password) return HttpResult(401, "")
            expired = false
            return encrypted("""{"result":"ZCFG_SUCCESS","sessionkey":"12345"}""")
        }
        if (expired) return HttpResult(401, "")
        if (method == "PUT") lastWrite = open(body!!)
        return encrypted("""{"result":"ZCFG_SUCCESS","Object":[{"INTF_Cell_ID":777,"INTF_RSRP":-95}]}""")
    }
}

class CoreTest {
    private fun dump(vararg pairs: Pair<String, String>) = Dump(pairs.associate { it.first to listOf(JSONObject(it.second)) })

    @Test
    fun encryptedLoginReadAndWrite() {
        val router = FakeRouter("secret")
        val log = DebugLog()
        val client = RouterClient(router, log)
        client.login("admin", "secret")
        assertEquals(777, client.dalGet("cellwan_status")[0].getInt("INTF_Cell_ID"))
        client.dalPut("cellwan", JSONObject().put("Enable", true))
        assertTrue(router.lastWrite!!.getBoolean("Enable"))
        assertTrue(router.calls.last().contains("sessionkey=12345"))
        assertFalse(log.text().contains("12345"))
        assertFalse(log.text().contains(Crypto.b64("secret".toByteArray())))
    }

    @Test
    fun expiredSessionRenewsForReadsOnly() {
        val router = FakeRouter("secret")
        val client = RouterClient(router, DebugLog())
        client.login("admin", "secret")
        router.expired = true
        client.dalGet("cellwan_status")
        assertEquals(2, router.logins)
        router.expired = true
        assertTrue(runCatching { client.dalPut("cellwan", JSONObject()) }.exceptionOrNull() is ApiException)
        assertEquals(2, router.logins)
    }

    @Test
    fun wrongPasswordIsNotRetried() {
        val router = FakeRouter("secret")
        val client = RouterClient(router, DebugLog())
        assertTrue(runCatching { client.login("admin", "bad") }.exceptionOrNull() is AuthException)
        assertEquals(1, router.logins)
        assertFalse(client.loggedIn)
    }

    @Test
    fun overHttpAChangedRouterKeyGetsNoPassword() {
        val trust = object : CertStore {
            override var fingerprint: String? = null
            override var rsaKey: String? = null
        }
        val own = FakeRouter("secret", secure = false)
        RouterClient(own, DebugLog(), trust).login("admin", "secret")
        assertNotNull(trust.rsaKey)
        val other = FakeRouter("secret", secure = false)
        val error = runCatching { RouterClient(other, DebugLog(), trust).login("admin", "secret") }.exceptionOrNull()
        assertTrue(error is CertificateChangedException)
        assertEquals(0, other.logins)
    }

    @Test
    fun linkDownShowsNoServiceInsteadOfDefaults() {
        val d = dump(
            "cellwan_status" to """{"INTF_Status":"Down","INTF_Network_In_Use":"Current___","INTF_Cell_ID":0,
            "INTF_PhyCell_ID":0,"NSA_PCI":0,"INTF_SINR":-20,"INTF_RSRP":-140}"""
        )
        val s = CellStatus.from(d)
        assertTrue(s.noService)
        assertEquals("No service", s.networkType)
        listOf(s.operator, s.cellId, s.pci, s.nrPci).forEach { assertNull(it) }
        assertNull(s.lte.sinr)
        assertEquals("STC 42001", CellStatus.operator("Current_STC_42001"))
        assertEquals(State.PROBLEM, Diagnosis.run(d, NetTest(null, null))[2].state)

        val rows = usageRows(
            listOf(
                Traffic("Default", 1, 6), Traffic("Cellular WAN", 1, 2), Traffic("Cellular WAN", 3, 4),
                Traffic("eth0.1", 1, 1), Traffic("ethIfaceSt 3", 0, 0, false)
            )
        )
        assertEquals(listOf("Cellular WAN", "LAN (Default)"), rows.map { it.name })
        assertEquals(4L, rows[0].received)
    }

    @Test
    fun simReadyAndPartlyReadableLocks() {
        val d = dump(
            "cellwan_status" to """{"USIM_Status":"DEVST_SIM_RDY"}""",
            "cellwan_band" to """{"INTF_Preferred_Access_Technology":"Auto"}"""
        )
        val steps = Diagnosis.run(d, NetTest(null, null))
        assertEquals(State.OK, steps[0].state)
        assertEquals(State.UNKNOWN, steps[6].state)
    }

    @Test
    fun apnAgainstSimOperator() {
        fun step(apn: String, online: Boolean?) = Diagnosis.run(
            dump(
                "cellwan_status" to """{"USIM_IMSI":"420030000000000"}""",
                "cellwan_mapn" to """{"AP_APN":"$apn"}""",
                "cellular" to """{"APN":"internet"}"""
            ),
            NetTest(online, online)
        )[4]
        assertEquals(State.WARNING, step("internet", false).state)
        assertTrue(step("internet", false).message.contains("web1 or web2"))
        assertFalse(step("web2", false).message.contains("usually"))
        assertEquals(State.WARNING, step("jawalnet.com.sa", false).state)
        assertTrue(step("internet", true).state != State.WARNING)
        assertEquals("Mobily", Diagnosis.simOperator(null, "mobily 42003")?.name)
        assertNull(Diagnosis.simOperator(null, "Vodafone"))
    }

    @Test
    fun bandsOnceAndCellularAddress() {
        assertEquals("B3 + B1 + n77 x2", CellStatus.bandList("B3,B1,n77,n77", "n77"))
        assertEquals("B3 + n78", CellStatus.bandList("B3", "n78"))
        assertEquals(
            listOf("B3: 1850, 20M", "B1: 300, 20M", "n77: 647424, 100M", "n77: 660768, 100M"),
            CellStatus.carriers("B3,B1,n77,n77", "1850,300,647424,660768", "20M,20M,100M,100M")
        )
        assertTrue(CellStatus.carriers("B3,B1", "1850", null).isEmpty())
        assertNull(CellStatus.bandList(null, null))
        fun wan(oid: String, json: String) = CellStatus.from(dump(oid to json)).wanIp
        assertEquals("10.20.30.40", wan("cellwan_status", """{"INTF_IP":"10.20.30.40","INTF_DNS_IP":"8.8.8.8"}"""))
        assertEquals("100.64.1.2", wan("status", """{"wan":[{"Name":"ETHWAN","ip_addr":"10.0.0.9"},{"X_ZYXEL_SrvName":"Cellular WAN","IPv4":[{"ip_addr":"100.64.1.2"}]}]}"""))
        assertNull(wan("cellwan_status", """{"DNS_IP":"8.8.8.8","Gateway_IP":"10.0.0.1"}"""))
    }

    @Test
    fun discoveryFollowsScriptsAndSkipsActions() {
        val site = mapOf(
            "/" to """<script src="js/app.1a2b3c.js"></script><script src=/js/vendor.js></script>""",
            "/js/app.1a2b3c.js" to """x="js/"+e+"."+{"chunk-abc":"0123abcd"}[e]+".js";get("/cgi-bin/DAL?oid=cellwan_band");var a="nr_pci_lock",b="cellwan_reset";post("cgi-bin/ATCommand")""",
            "/js/chunk-abc.0123abcd.js" to """DAL("PCI_Scan");q="/cgi-bin/DAL?oid=lte_neighbor"""" + "\n"
        )
        val found = Discovery.crawl { site[it] }
        assertEquals(listOf("/", "/js/app.1a2b3c.js", "/js/chunk-abc.0123abcd.js"), found.files)
        assertTrue(found.oids.containsAll(listOf("cellwan_band", "nr_pci_lock", "PCI_Scan", "lte_neighbor")))
        assertTrue("ATCommand" in found.paths)
        val probes = Discovery.probes(found.oids, listOf("cellwan_band"))
        assertTrue("nr_pci_lock" in probes && "lte_neighbor" in probes)
        assertFalse("cellwan_reset" in probes || "cellwan_band" in probes)
    }

    @Test
    fun gzipReply() {
        val zipped = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write("script text".toByteArray()) }
        }.toByteArray()
        val head = "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: ${zipped.size}\r\n\r\n".toByteArray()
        assertEquals("script text", RouterTransport.readReply((head + zipped).inputStream()).body)
    }

    @Test
    fun apnIsReadAndWrittenInTheActiveProfile() {
        val d = dump(
            "cellular" to """{"APN":"internet"}""",
            "cellwan_mapn" to """{"AP_APN":"web2","AP_ManualAPN":true,"AP_Other":"keep"}"""
        )
        assertEquals("web2", Planner.activeApn(d))
        val write = Planner.apn(d, "web1").writes.single()
        assertEquals("cellwan_mapn", write.oid)
        assertEquals("web1", write.obj.getString("AP_APN"))
        assertEquals("keep", write.obj.getString("AP_Other"))
        assertNull(Planner.activeApn(dump("cellular" to """{"APN":"internet"}""")))
    }

    @Test
    fun httpReplies() {
        fun read(raw: String) = RouterTransport.readReply(raw.replace("\n", "\r\n").byteInputStream())
        val sized = read("HTTP/1.1 200 OK\nContent-Length: 5\nSet-Cookie: a=1\nSet-Cookie: b=2\n\nhelloEXTRA")
        assertEquals("hello", sized.body)
        assertEquals(2, sized.headers.count { it.first == "Set-Cookie" })
        assertEquals("hello", read("HTTP/1.1 200 OK\nTransfer-Encoding: chunked\n\n3\nhel\n2\nlo\n0\n\n").body)
        assertEquals("to the end", read("HTTP/1.0 401 No\n\nto the end").body)
        assertTrue(runCatching { read("HTTP/1.1 200 OK\nContent-Length: 9\n\ncut") }.isFailure)
        assertTrue(runCatching { read("") }.isFailure)
    }

    @Test
    fun statusParsing() {
        val s = CellStatus.from(
            dump(
                "cellwan_status" to """{"INTF_RSRP":-101,"INTF_RSRQ":-240,"INTF_SINR":"5","INTF_Current_Access_Technology":"LTE",
                "NSA_Enable":true,"NSA_RSRP":-88,"INTF_Current_Band":"LTE_BC3","NSA_Band":"n78"}""",
                "status" to """{"wan":{"IPAddress":"100.70.1.2"}}"""
            )
        )
        assertEquals("5G NSA", s.networkType)
        assertEquals(-101.0, s.lte.rsrp!!, 0.0)
        assertNull(s.lte.rsrq)
        assertEquals("100.70.1.2", s.wanIp)
        assertEquals("5G SA", CellStatus.networkType("NR5G-SA", false))
        assertEquals(Quality.POOR, Rating.rsrp(-101.0))
    }

    private val bandDump = dump(
        "cellwan_band" to """{"INTF_Preferred_Access_Technology":"Auto",
            "INTF_Supported_Access_Technologies":"Auto,LTE,NR5G-NSA,NR5G-SA",
            "INTF_Band_Auto":true,
            "INTF_Supported_LTE_Bands":"LTE_BC1,LTE_BC3,LTE_BC7,LTE_BC20",
            "INTF_Preferred_LTE_Band":"LTE_BC1,LTE_BC3,LTE_BC7,LTE_BC20",
            "INTF_Supported_NR_Bands":["n1","n28","n78"],
            "INTF_Preferred_NR_Band":["n1","n28","n78"]}"""
    )

    @Test
    fun modeUsesRouterValues() {
        val expected = mapOf(Mode.AUTO to "Auto", Mode.LTE_ONLY to "LTE", Mode.NSA to "NR5G-NSA", Mode.SA to "NR5G-SA")
        for ((mode, value) in expected) {
            assertEquals(value, Planner.mode(bandDump, mode).writes.single().obj.getString("INTF_Preferred_Access_Technology"))
        }
    }

    @Test
    fun bandLockWritesOnlyListedBandsAndRevertRestoresAuto() {
        val plan = Planner.bands(bandDump, setOf(3, 8), setOf(78))
        val obj = plan.writes.single().obj
        assertEquals("LTE_BC3", obj.getString("INTF_Preferred_LTE_Band"))
        assertEquals("""["n78"]""", obj.getJSONArray("INTF_Preferred_NR_Band").toString())
        assertFalse(obj.getBoolean("INTF_Band_Auto"))
        assertTrue(plan.problems.single().contains("B8"))

        val locked = Dump(mapOf("cellwan_band" to listOf(obj)))
        assertEquals(listOf("Manual band selection is on"), Planner.activeLocks(locked))
        assertTrue(Planner.revert(locked).writes.single().obj.getBoolean("INTF_Band_Auto"))
    }

    @Test
    fun mixedBandListKeepsTheOtherFamily() {
        val d = dump("cellwan_band" to """{"INTF_Preferred_Bands":"B1,B3,n1,n78","INTF_Supported_Bands":"B1,B3,n1,n78"}""")
        assertEquals("B3,n1,n78", Planner.bands(d, setOf(3), emptySet()).writes.single().obj.getString("INTF_Preferred_Bands"))
        assertFalse(Planner.bands(d, setOf(40), emptySet()).possible)
    }

    @Test
    fun unknownFirmwareWritesNothing() {
        val d = dump("cellwan_status" to """{"INTF_RSRP":-90}""")
        assertFalse(Planner.mode(d, Mode.SA).possible)
        assertFalse(Planner.bands(d, setOf(3), setOf(78)).possible)
        assertFalse(Planner.revert(d).possible)
        assertFalse(Planner.apn(d, "x").possible)
        assertFalse(Planner.pin(d, "1234").possible)
        assertFalse(Planner.cellLockSupported(d))
        assertNull(Planner.reconnect(d))
    }

    @Test
    fun reconnectAndCellLock() {
        val d = dump("cellwan" to """{"DataEnable":1}""", "cellwan_lock" to """{"Enable":false,"PCI":0,"EARFCN":0}""")
        val (off, on) = Planner.reconnect(d)!!
        assertEquals(0, off.obj.getInt("DataEnable"))
        assertEquals(1, on.obj.getInt("DataEnable"))
        val lock = Planner.cellLock(d, 101, 1850).writes.single().obj
        assertTrue(lock.getBoolean("Enable"))
        assertEquals(101, lock.getInt("PCI"))
        assertNotNull(lock.get("EARFCN"))
    }

    @Test
    fun diagnosis() {
        val bad = dump("cellwan_status" to """{"USIM_Status":"SIM_PIN_REQUIRED","INTF_RSRP":-115,"INTF_Reject_Cause":11}""")
        val steps = Diagnosis.run(bad, NetTest(dnsOk = false, pingOk = false))
        assertEquals(7, steps.size)
        assertEquals(Fix.ENTER_PIN, steps[0].fix)
        assertEquals(State.PROBLEM, steps[2].state)
        assertEquals(State.WARNING, steps[3].state)
        assertEquals(Fix.RECONNECT, steps[5].fix)

        val empty = Diagnosis.run(Dump(emptyMap()), NetTest(null, null))
        assertTrue(empty.all { it.state == State.UNKNOWN })

        val notInserted = Diagnosis.run(dump("cellwan_status" to """{"USIM_Status":"NOT_INSERTED"}"""), NetTest(true, true))
        assertEquals(State.PROBLEM, notInserted[0].state)
        val ready = Diagnosis.run(dump("cellwan_status" to """{"USIM_Status":"DEVST_PRESENT_AND_READY"}"""), NetTest(true, true))
        assertEquals(State.OK, ready[0].state)
    }

    @Test
    fun webCallsAreSanitisedAndOnlyReadsReplayed() {
        val call = WebCalls.describe("GET", "/cgi-bin/DAL", "oid=log&sessionkey=9&_=123")
        assertEquals("GET /cgi-bin/DAL?oid=log", call)
        assertNull(WebCalls.describe("GET", "/js/app.js", null))
        val calls = listOf(
            call!!, "GET /cgi-bin/DAL?oid=log_setting", "GET /cgi-bin/UserLogout", "GET /cgi-bin/UserLoginCheck",
            "GET /cgi-bin/Log?action=clear", "POST /cgi-bin/Log", "GET /cgi-bin/DAL?oid=cellwan_status"
        )
        assertEquals(listOf("/cgi-bin/DAL?oid=log"), WebCalls.logPaths(calls))
        assertEquals(3, WebCalls.readable(calls).size)
        val line = WebCalls.formatLog("""{"Object":[{"time":"t1","msg":"up"}]}""")
        assertTrue(line == "t1 | up" || line == "up | t1")
        assertEquals("plain line", WebCalls.formatLog("plain line"))
    }

    @Test
    fun trafficWithZyxelStyleNameArray() {
        val t = trafficCounters(
            listOf(JSONObject("""{"ipIface":[{"X_ZYXEL_SrvName":"WWAN"}],"ipIfaceSt":[{"BytesReceived":10,"BytesSent":5}]}"""))
        )
        assertEquals("WWAN", t.single().name)
        assertEquals(10L, t.single().received)
    }
}
