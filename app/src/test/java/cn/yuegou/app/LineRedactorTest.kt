package cn.yuegou.app

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LineRedactorTest {
    @Test fun everySplitRetainsTheSamePublicText() {
        val text = "path hTtPs://example.org/file?token=sh with http://user:password@example.org/a " +
            "//user:password@example.org/p?key=value <https://example.org/b#fragment> https://example.org/c?key=value"
        val expected = cleanUrls(text)
        for (secret in listOf("token", "password", "fragment", "key", "value")) {
            assertFalse(expected.contains(secret))
        }
        for (split in 0..text.length) {
            val filter = LineRedactor()
            val out = filter.append(text.take(split), false) + filter.append(text.drop(split), true)
            assertEquals("split at $split", expected, out)
        }
        val filter = LineRedactor()
        val oneByOne = buildString {
            text.forEach { append(filter.append(it.toString(), false)) }
            append(filter.append("", true))
        }
        assertEquals(expected, oneByOne)
    }

    @Test fun markdownRedactsDecodedDestinationsAndKeepsValidLinkSyntax() {
        val renderer = ProseRenderer()
        val source = """
            [normal](https://example.org/view?token=SECRET)
            [credentials](https&#58;//user:password@example.org/?token=SECRET)
            ![relative](//user:password@example.org/image?token=SECRET)
            ![entity](https:&#47;&#47;user:password@example.org/image?token=SECRET)
            [query](readme.md?token=SECRET "https://example.org?token=SECRET")
            https&#58;//example.org/view?token=SECRET
            [reference][ref]

            [ref]: https://example.org/a?token=SECRET
        """.trimIndent()
        for (target in Target.entries) {
            val text = renderer.render(source, target)
            assertFalse(text.contains("password"))
            assertFalse(text.contains("SECRET"))
            assertTrue(text.contains("normal"))
            if (target == Target.Markdown) {
                assertTrue(text.contains("[normal](https://example.org/view)"))
            }
            if (target == Target.HTML) {
                val link = Jsoup.parse(text).selectFirst("a")
                assertEquals("normal", link?.text())
                assertEquals("https://example.org/view", link?.attr("href"))
            }
        }
    }

    @Test fun veryLongUrlCannotLeakUserInfoOrQueryAcrossWrites() {
        val filter = LineRedactor()
        val out = buildString {
            append(filter.append("begin https://user:", false))
            repeat(12) { append(filter.append("z".repeat(100_000), false)) }
            append(filter.append("@example.org/?token=hidden", false))
            append(filter.append("&value=hidden end https://example.org/p?a=b", true))
        }
        assertEquals("begin [网址] end https://example.org/p", out)
    }

    @Test fun literalMarkdownFallbackDecodesBeforeRedactionAtEveryBoundary() {
        val source = "head [x](https:&#47;&#47;user:password@example.org/?key=SECRET) [y](doc?token=SECRET) end"
        for (split in 0..source.length) {
            val filter = LineRedactor(markdown = true)
            val result = filter.append(source.take(split), false) + filter.append(source.drop(split), true)
            assertFalse(result.contains("password"))
            assertFalse(result.contains("SECRET"))
            assertTrue(result.startsWith("head ") && result.endsWith(" end"))
        }
    }
}
