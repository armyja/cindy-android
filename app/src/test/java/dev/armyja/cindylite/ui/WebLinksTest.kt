package dev.armyja.cindylite.ui

import org.junit.Assert.*
import org.junit.Test

class WebLinksTest {
    private fun links(line: String) = inlineTokens.findAll(line).mapNotNull { it.webLink() }.toList()

    @Test fun bareLinksKeepTheirTextAndExcludeChinesePunctuation() {
        val found = links("请看：https://example.org/中文，另一个是（www.example.com/a?q=one&x=2#part）。")
        assertEquals(listOf("https://example.org/中文", "www.example.com/a?q=one&x=2#part"),
            found.map { it.label })
        assertEquals("https://www.example.com/a?q=one&x=2#part", found.last().url)
        assertEquals("http://example.org/", links("HTTP://EXAMPLE.ORG!").single().url)
    }

    @Test fun wrappersAreNotClickableButBalancedUrlParenthesesAre() {
        val wiki = "https://example.org/wiki/A_(B)"
        assertEquals(WebLink(wiki, wiki, ")."), links("($wiki).").single())
        assertEquals(WebLink(wiki, wiki, ")查看"), links("点($wiki)查看").single())
        assertEquals(WebLink("文章", wiki, ""), links("[文章]($wiki)").single())
        assertEquals("https://[2001:db8::1]/", links("[https://[2001:db8::1]]").single().url)
        assertEquals(WebLink("站点", "https://www.example.com/", ""),
            links("[站点](<www.example.com>)").single())
    }

    @Test fun taskAndDirectoryLinksDoNotBecomeWebIntents() {
        val text = "cindy://session/a [任务](xdt-maker://session/b) [文件夹](</a/folder/>) [网页](https://example.org)"
        assertEquals(listOf(WebLink("网页", "https://example.org/", "")), links(text))
        assertEquals(4, inlineTokens.findAll(text).count())
    }

    @Test fun inlineCodeAndFencesKeepUrlsLiteral() {
        assertTrue(links("`https://example.org` and `[a](http://example.org)`").isEmpty())
        val blocks = markdownBlocks("```text\nhttps://example.org\n```\nwww.example.com", false)
        assertTrue(blocks.first() is Block.Code)
        assertEquals("https://www.example.com/", links((blocks.last() as Block.Prose).value).single().url)
        assertTrue(markdownBlocks("https://example.org", startsInCode = true).single() is Block.Code)
    }

    @Test fun schemesCredentialsAndAmbiguousHostsNeverBecomeWebIntents() {
        for (url in listOf("javascript:alert(1)", "intent://example.org", "data:text/plain,hello",
            "ftp://www.example.org/", "file:///demo", "user@www.example.org", "https://user@example.org/",
            "https://user:pass@www.example.org/", "http://@example.org", "https:///example.org",
            "https://host:99999", "https://host\\\\@example.org/", "https://example.org/\u202Etext")) {
            assertTrue(url, links(url).isEmpty())
            assertTrue(url, links("[点这里]($url)").isEmpty())
        }
        assertTrue(links("https://example.org/" + "a".repeat(8192)).isEmpty())
    }

    @Test fun hardCutsKeepLongWebAddressesAndMarkdownLabelsTogether() {
        val url = "https://example.org/wiki/A_(B)?q=" + "a".repeat(1900)
        val prefix = "中文段落"
        for (link in listOf(url, "[查看 网页]($url)", "[查看 网页](<$url>)", "www.example.com/中文路径")) {
            val line = prefix + link + "，后面的句子"
            val expected = prefix.length + link.length
            for (cut in listOf(prefix.length + 1, prefix.length + 3, expected / 2, expected - 1)) {
                assertEquals(expected, webLinkBoundary(line, 0, cut))
            }
        }
    }

    @Test fun hardCutsDoNotExtendPlainTextOrTurnOversizedAddressesIntoPartialLinks() {
        val text = "https://example.org/ done " + "word".repeat(30_000)
        assertEquals(768, webLinkBoundary(text, 0, 768))
        assertEquals(768, webLinkBoundary(text, 100, 768))
        val huge = "https://example.org/" + "a".repeat(100_000)
        val boundary = webLinkBoundary(huge, 0, 1536)
        assertEquals(MAX_WEB_URL + 1, boundary)
        assertTrue(links(huge.take(boundary)).isEmpty())
        assertEquals(huge.length, webLinkBoundary(huge, 0, huge.length))
    }
}
