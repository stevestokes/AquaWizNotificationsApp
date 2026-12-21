package app.aquawiznotifier

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class ReefCloudTest {
    private val project=ReefProject("abcdefghijklmnopqrst","sb_publishable_test")
    @Test fun rejectsSecretOrArbitraryHost() {
        assertTrue(runCatching { ReefProject(project.ref,"sb_secret_test") }.isFailure)
        assertTrue(runCatching { ReefProject("example.org/path",project.key) }.isFailure)
    }
    @Test fun onlyReaderCanConnect() {
        for (role in listOf("reader","collector","")) {
            val client=ReefCloud(project) { _,_,_,_ -> """[{"role_name":"$role"}]""" }
            assertEquals(role=="reader",runCatching { client.checkReader("token") }.isSuccess)
        }
    }
    @Test fun snapshotAgeAndMissingValues() {
        val client=ReefCloud(project) { _,path,token,body ->
            assertTrue(path.contains("source=eq.apex"))
            assertEquals("token",token)
            assertNull(body)
            """[{"observed_at":"2026-12-21T04:38:00+00:00","payload":{"inputs":{"9_1":423}}}]"""
        }
        val s=client.latest("token")
        assertEquals("423",s.value("9_1"))
        assertEquals("—",s.value("9_0"))
        assertTrue(s.age(s.at.plusSeconds(180)).startsWith("Stale"))
        assertEquals("Just received",s.age(s.at))
    }
    @Test fun neverSavesPassword() {
        val client=ReefCloud(project) { _,_,_,_ ->
            """{"access_token":"a","refresh_token":"r","expires_in":3600}"""
        }
        assertFalse(client.signIn("reader","private-password").toString().contains("private-password"))
        assertEquals("r",client.refresh("old").getString("refresh"))
    }
}