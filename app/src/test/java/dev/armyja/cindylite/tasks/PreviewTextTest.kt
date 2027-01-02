package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import org.junit.Assert.*
import org.junit.Test

class PreviewTextTest : LocalizedTest() {
    @Test fun truncatedDestinationsAndUnfinishedEmphasis() {
        assertEquals("#20654", previewLine("[#20654](https://example.org/very/l..."))
        assertEquals("更值得优先排查手机端 Cindy Li...", previewLine("**更值得优先排查手机端 Cindy Li..."))
        assertEquals("图片 一份指南", previewLine("![图片](https://example.org/a(b)c) [**一份指南**](</path to/doc>)"))
        assertEquals("Read issue [#4]", previewLine("Read [issue [#4]](url)"))
        assertEquals("Read issue #4", previewLine("Read [issue **#4**](https://host/a(b))"))
        assertEquals("剪辑", previewLine("[剪辑](https://example.org/" + "z".repeat(5000) + ")"))
    }

    @Test fun typographyAndNestedCodeKeepIdentifiers() {
        assertEquals("加粗 文件_name hello world 删除 斜体", previewLine("**加粗 `文件_name`** __hello__ *world* ~~删除~~ _斜体_"))
        assertEquals("a * b 2*3 my_var_name a < b", previewLine("a * b 2*3 my_var_name a < b"))
        assertEquals("a_b **literal**", previewLine("`a_b` \\*\\*literal\\*\\*"))
        assertEquals("echo ** abc <x>", previewLine("```sh\necho **\nabc <x>\n```"))
    }

    @Test fun headingsQuotesListsAndTable() {
        assertEquals("标题 引用 第一项 第二项 第三项", previewLine("# 标题\n> 引用\n1. 第一项\n- [x] 第二项\n* 第三项"))
        assertEquals("名字 得分 小明 95", previewLine("|名字|**得分**|\n| :--- | ---: |\n| 小明 | `95` |"))
        assertEquals("Name Score John 92", previewLine("Name | Score\n--- | ---\nJohn | 92"))
        assertEquals("One Two", previewLine("One\n---\nTwo"))
    }

    @Test fun htmlAndEntitiesDoNotConsumeOrdinaryComparisons() {
        assertEquals("A & B <tag> 中文 😀", previewLine("<p>A &amp; <b>B</b></p><br/>&lt;tag&gt;&nbsp;&#20013;文 &#x1F600;"))
        assertEquals("safe", previewLine("<a href=\"unknown\">safe</a>"))
        assertEquals("1 < 3 && 5 > 3", previewLine("1 < 3 && 5 > 3"))
    }

    @Test fun clientHeaderAndCardContentsAreNeverPartOfThePreview() {
        assertEquals("正文", previewLine("[客户端说明] meta\r\n\r\n**正文**\n```cindy-ui\nsecret"))
        assertEquals("［互动内容］", previewLine("[客户端说明] hi\n\n```cindy-ui\nsecret"))
        assertEquals("", previewLine("[客户端说明] incomplete"))
        assertEquals("", previewLine("![private](data:image/png;BASE64,fragment"))
        assertEquals("", previewLine("data:video/mp4;base64,fragment"))
    }

    @Test fun limitsApplyToRenderedUnicodeAndMalformedInput() {
        assertEquals(299, previewLine("a".repeat(299) + "😀").length)
        assertEquals("abc", previewLine(" ".repeat(123) + "abc"))
        assertTrue(previewLine("[".repeat(200000)).length <= 300)
        assertEquals("x", previewLine("&#9999999;x"))
    }
}
