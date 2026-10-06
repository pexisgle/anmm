package dev.pexisgle.anmm

import dev.pexisgle.anmm.network.taskLink
import org.junit.Assert.*
import org.junit.Test

class TaskLinkTest {
    @Test
    fun webLinksKeepJapanesePathsQueriesAndFragments() {
        for (url in
            listOf(
                "https://example.com/日本語?q=メモ#予定",
                "http://localhost:8080/path",
                "HTTPS://example.com/a%20b",
                "https://[::1]/",
            )) {
            assertEquals(url, taskLink(url))
        }
    }

    @Test
    fun unsafeAndMalformedLinksAreRejected() {
        for (url in
            listOf(
                "",
                "example.com",
                "javascript:alert(1)",
                "intent://example.com",
                "file:///a",
                "https://user:pass@example.com",
                "https://example.com/a b",
                "https://example.com/\n",
                "https://example.com\\evil",
                "https:///path",
                "https://example.com:65536",
                "https://example.com/%zz",
                "https://example.com/" + "a".repeat(2048),
            )) {
            assertNull(url, taskLink(url))
        }
    }
}
