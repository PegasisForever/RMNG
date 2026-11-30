package dev.rmng.watch.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WebLinkTest {
    @Test
    fun aCloneOpensAsTheCloneParameterOfTheServerRoot() {
        assertEquals("https://rmng.example.com/?clone=we-142", WebLink.clone("https://rmng.example.com", "we-142"))
    }

    @Test
    fun theUrlIsNormalizedAsTheStoreKeepsIt() {
        assertEquals("https://rmng.example.com/?clone=we-142", WebLink.clone("  rmng.example.com/// ", "we-142"))
        assertEquals("http://100.64.0.7:8080/?clone=we-142", WebLink.clone("http://100.64.0.7:8080/", "we-142"))
    }

    @Test
    fun aServerUnderAPathKeepsItsPath() {
        assertEquals("https://example.com/rmng/?clone=we-142", WebLink.clone("https://example.com/rmng", "we-142"))
    }

    @Test
    fun theIdIsEncodedAsOneQueryValue() {
        assertEquals("https://h/?clone=a%26b%3Dc%2Fd+e%23f", WebLink.clone("https://h", "a&b=c/d e#f"))
    }

    @Test
    fun noServerUrlGivesNoPage() {
        assertNull(WebLink.clone(null, "we-142"))
        assertNull(WebLink.clone("   ", "we-142"))
    }
}
