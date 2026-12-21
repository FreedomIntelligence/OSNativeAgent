package org.osnative.collections.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionLinkPolicyTest {
    @Test fun `supported links retain host query fragment unicode and explicit ports`() {
        listOf("https://example.com", "http://example.com/path?q=one#two",
            "HTTPS://EXAMPLE.COM/path", "https://例子.测试/说明", "http://localhost:8080/",
            "http://[::1]:8080/").forEach { assertTrue(it, CollectionLinkPolicy.isWebLink(it)) }
    }
    @Test fun `invalid links cannot be stored as usable web links`() {
        listOf("abc", "", "https://", "https:///path", "https://bad host/", "https://bad_host/",
            "https://example.com:bad", "https://example.com:65536", "javascript:alert(1)",
            "content://example/document/1", "https://example.com/\nnext")
            .forEach { assertFalse(it, CollectionLinkPolicy.isWebLink(it)) }
    }
}
