package com.opentalk.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlPolicyTest {
    @Test
    fun httpsIsAlwaysAllowed() {
        assertTrue(UrlPolicy.isAllowed("https://api.example.com/v1"))
        assertTrue(UrlPolicy.isAllowed("https://8.8.8.8/x"))
        assertTrue(UrlPolicy.isAllowed("  https://api.example.com  "))
    }

    @Test
    fun httpToPublicHostsIsRejected() {
        assertFalse(UrlPolicy.isAllowed("http://stt.example.com/v1"))
        assertFalse(UrlPolicy.isAllowed("http://8.8.8.8:8080"))
        assertFalse(UrlPolicy.isAllowed("http://172.32.0.1")) // just outside 172.16/12
        assertFalse(UrlPolicy.isAllowed("http://100.128.0.1")) // just outside 100.64/10
        assertFalse(UrlPolicy.isAllowed("http://192.169.0.1"))
    }

    @Test
    fun httpToPrivateHostsIsAllowed() {
        for (url in listOf(
            "http://localhost:11434/v1", "http://0.0.0.0:8080", "http://127.0.0.1:8080/v1", "http://127.1.2.3",
            "http://10.0.0.5", "http://192.168.1.20:8000", "http://172.16.0.1", "http://172.31.255.255",
            "http://100.64.0.1", "http://100.127.255.254", "http://169.254.10.10",
            "http://nas.local/v1", "http://box.tail1234.ts.net:9000", "http://[::1]:8080/v1",
            "http://[fd12:3456::1]/v1", "http://[fc00::1]", "http://[fe80::1]", "http://[feb0::1]",
        )) {
            assertTrue(url, UrlPolicy.isAllowed(url))
        }
    }

    @Test
    fun ipv6PublicAddressesOverHttpAreRejected() {
        assertFalse(UrlPolicy.isAllowed("http://[2001:db8::1]/v1"))
        assertFalse(UrlPolicy.isAllowed("http://[fec0::1]")) // site-local is not link-local
    }

    @Test
    fun hostCaseAndCredentialsAreHandled() {
        assertTrue(UrlPolicy.isAllowed("http://LOCALHOST:1234"))
        assertTrue(UrlPolicy.isAllowed("http://user:pw@192.168.0.2/x"))
        assertFalse(UrlPolicy.isAllowed("http://user@localhost.evil.com/x"))
    }

    @Test
    fun malformedAndNonHttpSchemesAreRejected() {
        assertFalse(UrlPolicy.isAllowed(""))
        assertFalse(UrlPolicy.isAllowed("api.example.com/v1")) // no scheme: callers add https:// first
        assertFalse(UrlPolicy.isAllowed("ftp://192.168.0.1"))
        assertFalse(UrlPolicy.isAllowed("file:///etc/passwd"))
        assertFalse(UrlPolicy.isAllowed("https://"))
        assertFalse(UrlPolicy.isAllowed("http://[::1"))
    }

    @Test
    fun backslashAndControlCharactersAreRejectedBecauseOkHttpReadsThemDifferently() {
        val bs = 92.toChar()
        val nl = 10.toChar()
        val tab = 9.toChar()
        assertFalse(UrlPolicy.isAllowed("http://evil.example.com" + bs + "@10.0.0.5/v1"))
        assertFalse(UrlPolicy.isAllowed("http://evil.com" + bs + "@10.0.0.1"))
        assertNull(UrlPolicy.parse("https://api.example.com" + bs + "x"))
        assertNull(UrlPolicy.originOrNull("http://evil.com" + bs + "@10.0.0.1"))
        assertFalse(UrlPolicy.isAllowed("http://10.0.0.5/v1" + nl + "@evil.com"))
        assertFalse(UrlPolicy.isAllowed("http://10.0.0.5" + tab + ".evil.com/v1"))
        assertFalse(UrlPolicy.isAllowed("http://10.0.0.5 .evil.com"))
    }

    @Test
    fun octetsMustBeRealNumbers() {
        assertFalse(UrlPolicy.isPrivateHost("10.0.0.256"))
        assertFalse(UrlPolicy.isPrivateHost("10.0.0"))
        assertFalse(UrlPolicy.isPrivateHost("10.0.0.x"))
        assertFalse(UrlPolicy.isPrivateHost("+10.0.0.1"))
    }

    @Test
    fun parseSplitsTheUrl() {
        val p = assertNotNull(UrlPolicy.parse("https://Host.Example.com:8443/v1/audio?api-version=2024#frag"))
        assertEquals("https", p.scheme)
        assertEquals("host.example.com", p.host)
        assertEquals("https://Host.Example.com:8443", p.origin)
        assertEquals("/v1/audio", p.path)
        assertEquals("api-version=2024", p.query)
        assertNull(UrlPolicy.parse("not a url"))
    }

    @Test
    fun originOrNullOnlyForAllowedUrls() {
        assertEquals("https://api.openai.com", UrlPolicy.originOrNull("https://api.openai.com/v1/responses"))
        assertEquals("http://localhost:11434", UrlPolicy.originOrNull("http://localhost:11434/v1"))
        assertNull(UrlPolicy.originOrNull("http://stt.example.com/v1"))
        assertNull(UrlPolicy.originOrNull("garbage"))
    }

    private fun <T : Any> assertNotNull(value: T?): T {
        org.junit.Assert.assertNotNull(value)
        return value!!
    }
}
