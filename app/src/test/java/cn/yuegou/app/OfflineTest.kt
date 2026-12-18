package cn.yuegou.app

import cn.yuegou.storage.BookFormat
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class OfflineTest {
    private val base = URI("https://example.org/a/readme")
    @Test fun blocksUnsafeRedirectsAndCredentials() {
        for (url in listOf("javascript:void(0)", "file:///tmp/secret", "http://example.org", "https://a:b@example.org")) {
            assertThrows(java.io.IOException::class.java) { checkedAddress(url,base) }
        }
        assertThrows(java.io.IOException::class.java) { checkedAddress("//example.org") }
        assertEquals("https://example.org/img",checkedAddress("../img",base).toString())
    }
    @Test fun blocksLoopbackPrivateAndLinkLocalDestinations() {
        for (url in listOf(
            "http://127.0.0.1/x", "http://localhost/x", "http://10.0.0.1/x",
            "http://172.16.0.1/x", "http://192.168.1.1/x", "http://169.254.169.254/latest/meta-data",
            "http://0.0.0.0/x", "http://[::1]/x", "http://[fc00::1]/x", "http://100.64.0.1/x")) {
            assertThrows("expected blocked: $url", java.io.IOException::class.java) { checkedAddress(url) }
        }
        assertEquals("https://example.org/a", checkedAddress("https://example.org/a").toString())
        assertEquals("https://example.org/a", checkedAddress("https://example.org/a", URI("https://example.org/root")).toString())
    }
    @Test fun rejectsLoginAndScriptShells() {
        for (body in listOf(
            "<form><input type=password></form><p>请登录</p>", "<p>Enable JavaScript</p>", "<script>run()</script>",
            "<article><p>Loading...</p><script>run()</script></article>",
            "<article><h1>消息</h1><p>正在加载…</p></article>",
            "<article><h1>Title</h1><p>Loading...</p><p>Loading...</p></article>",
            "<article><p>https://example.org/</p></article>",
            "<main><p>Subscribe to continue reading</p></main>",
        )) {
            assertThrows(java.io.IOException::class.java) { extractArticle(Jsoup.parse(body)) }
        }
        for (body in listOf("", "Please sign in to continue", "登录后阅读全文", "Loading...", base.toString(),
            "# Title\n\nLoading...", "https://example.org/?signed=" + "a".repeat(3000))) {
            assertThrows(java.io.IOException::class.java) { markdownArticle(body,base) }
        }
    }
    @Test fun onlyMarkdownImageNodesScheduleDownloads() {
        val sample = "~~~md\n![example](/example.png)\n~~~\n\n`![code](/code.png)`"
        val body = "$sample\n\n![diagram][figure]\n\n[figure]: ../diagram.png"
        val article = markdownArticle(body,base)
        assertEquals("https://example.org/diagram.png",article.images.keys.single())
        assertTrue(article.markdown.contains(sample))
        assertTrue(article.markdown.contains("![diagram](assets/0.img)"))
        val plain = markdownArticle("example: ![code](/code.png)",base,plainText=true)
        assertTrue(plain.images.isEmpty())
    }
    @Test fun keepsReadableArticlesWithUnrelatedSignInControls() {
        val article = extractArticle(Jsoup.parse("""
            <header><form><input type=password></form></header>
            <article><h1>Sign in with OAuth</h1><p>Compare access tokens and refresh tokens.</p></article>
        """))
        assertTrue(article.markdown.contains("Compare access tokens"))
        assertTrue(markdownArticle("# Sign in with OAuth\n\nCompare token types.",base).markdown.contains("token types"))
    }
    @Test fun localizesImagesAndKeepsTechnicalStructure() {
        val article = extractArticle(Jsoup.parse("""
            <title>Title</title><nav>bad</nav><main><h2>Entry</h2><p>Text</p><script>bad</script>
            <pre>    val i = 1</pre><img src="/diagram.png" alt="diagram"><table><tr><td>cell</td></tr></table></main>
        """,base.toString()))
        assertEquals("https://example.org/diagram.png",article.images.keys.single())
        for (term in listOf("## Entry","    val i","|cell|","assets/0.img"))
            assertTrue(article.markdown.contains(term))
        assertFalse(article.markdown.contains("bad"))
        assertEquals(article.images, markdownArticle("![diagram](../diagram.png)",base).images)
    }
    @Test fun exportsRejectActiveContentAndSensitiveQueries() {
        val result = ProseRenderer().render("# Lab\n\n<script>alert(1)</script>\nhttps://example.org/?token=a)b&secret=1",Target.HTML)
        assertTrue(result.contains("<h1>Lab</h1>"))
        for (bad in listOf("token","secret","<script>")) assertFalse(result.contains(bad))
        assertFalse(cleanUrls("https://a:password@example.org").contains("password"))
        assertEquals(10,BookFormat.entries.sumOf { targets(it).size })
        assertTrue(targets(BookFormat.LINK).isEmpty())
    }
}
