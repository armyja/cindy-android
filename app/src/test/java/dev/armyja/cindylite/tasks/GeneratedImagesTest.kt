package dev.armyja.cindylite.tasks

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GeneratedImagesTest {
    private val root = "cindy-media://blobs/"
    private val hash = "a1".repeat(32)
    private val png = "$root$hash.png"
    private val webp = "$root$hash.webp"
    private val jpg = "$root$hash.jpg"
    private val mark = "![示例]($png)"

    @Test fun acceptsOnlyTheExactManagedImageFormat() {
        for (url in listOf(png, jpg, "$root$hash.jpeg", webp)) assertTrue(url, isManagedImageUrl(url))
        for (url in listOf("", "$png\n", "$png ", " $png", "$png?p=1", "$jpg#test", "$webp/extra",
            "$root/$hash.png", "$root../$hash.png", "$root$hash.GIF", "$root$hash.svg", "$root$hash.mp4",
            "$root$hash.bmp", "$root$hash.jpeg.exe", png.replace("a1", "A1"), jpg.dropLast(5) + ".jpg",
            "file:///tmp/a.png", "https://example.org/$hash.png", "data:image/png;base64,AQ==",
            "xdt-image://$hash.png", "$root$hash%2Epng")) {
            assertFalse(url, isManagedImageUrl(url))
            assertTrue(generatedImages("imagegen", JSONObject().put("xdt_image_url", url)).isEmpty())
        }
    }

    @Test fun nativeCodexImagegenStoresJsonTextAndDeliveryIdentitiesAreNotBlobHashes() {
        val receipt = JSONObject().put("state", "stored").put("id", "b".repeat(64))
        val result = JSONObject().put("ok", true).put("kind", "generation").put("generation_status", "completed")
            .put("native_image_delivery", receipt).put("xdt_image_url", png).put("text", "已生成")
        assertEquals(listOf(png), generatedImages("imagegen", result.toString()))
        assertEquals(listOf(png), generatedImages("imagegen", result))
        receipt.put("state", "failed")
        assertTrue(generatedImages("imagegen", result.toString()).isEmpty())
        receipt.put("state", "pending")
        assertTrue(generatedImages("imagegen", result).isEmpty())
    }

    @Test fun explicitOutputsAreUniqueAndKeepDeliveryOrder() {
        val result = JSONObject().put("xdt_image_url", png).put("xdt_image_urls", JSONArray().put(jpg).put(png))
            .put("xdt_media_produced", JSONArray().put("$root$hash.mp4").put(jpg).put(webp))
        assertEquals(listOf(png, jpg, webp), generatedImages("image_gen__imagegen", result))
        val projected = JSONObject().put("ok", true).put("result", result).put("xdt_image_url", webp)
        assertEquals(listOf(webp, jpg, png), generatedImages("mcp:cindy:media", projected.toString()))
        result.put("_xdt_render_image", false)
        assertTrue(generatedImages("imagegen", projected.put("_xdt_render_image", true)).isEmpty())
    }

    @Test fun reservedInlineAndNonPresentationFieldsAreNeverRead() {
        val result = JSONObject().put("xdt_image_url", png)
        val outer = JSONObject().put("result", result).put("input", result).put("diagnostics", result)
        assertTrue(generatedImages("imagegen", outer).isEmpty())
        assertTrue(generatedImages("imagegen", outer.put("ok", false)).isEmpty())
        result.put("xdt_media_inline", true)
        assertTrue(generatedImages("imagegen", outer.put("ok", true)).isEmpty())
        assertEquals(listOf(jpg), generatedImages("imagegen", outer.put("xdt_image_url", jpg)))
        assertTrue(generatedImages("imagegen", outer.put("type", "tool_result_compacted")).isEmpty())
        assertTrue(generatedImages("imagegen", JSONObject().put("url", png).put("text", mark)).isEmpty())
        for (value in listOf(null, "", png, "{xdt_image_url:", "$result trailing", JSONArray().put(result))) {
            assertTrue(generatedImages("imagegen", value).isEmpty())
        }
    }

    @Test fun processImagesAreOnlyFinalForTheDedicatedGenerationTool() {
        val process = JSONArray().put(JSONObject().put("kind", "image").put("url", png))
            .put(JSONObject().put("kind", "video").put("url", webp))
        val result = JSONObject().put("text", "完成").put("cindy_process_media", process)
        assertEquals(listOf(png), generatedImages("generate_image", result.toString()))
        for (name in listOf("Read", "imagegen", "mcp:other:generate_image", "mcp__other__generate_image")) {
            assertTrue(name, generatedImages(name, result).isEmpty())
        }
        assertEquals(listOf(webp), generatedImages("generate_image", result.put("xdt_image_url", webp)))
        result.remove("xdt_image_url")
        assertTrue(generatedImages("generate_image", result.put("xdt_video_url", "$root$hash.mp4")).isEmpty())
    }

    @Test fun assistantImagesKeepOnlyVisibleBlocksAndDirectAttachments() {
        val blocks = JSONArray().put(JSONObject().put("type", "text").put("text", mark))
            .put(JSONObject().put("type", "image").put("source", JSONObject().put("url", jpg)))
            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", webp)))
            .put(JSONObject().put("type", "media").put("kind", "image").put("url", png))
        val assistant = JSONObject().put("type", "message").put("content", blocks)
            .put("images", JSONArray().put(JSONObject().put("url", "$root$hash.jpeg")))
        assertEquals(listOf(png, jpg, webp, "$root$hash.jpeg"), assistantImages(assistant))
        for (type in listOf("thinking", "tool_use", "tool_result", "reasoning", "file", "video")) {
            assertTrue(assistantImages(JSONObject().put("type", type).put("text", mark)
                .put("content", blocks).put("url", png)).isEmpty())
        }
        assertTrue(assistantImages(JSONObject().put("input", blocks)).isEmpty())
        assertTrue(assistantImages("只是一段地址 $png [链接]($png)").isEmpty())
    }

    @Test fun strippingOnlyRemovesRenderedMarkdownAndPreservesCodeAndLineEndings() {
        val hidden = listOf("`$mark`", "``带 ` 的 $mark``", "```kotlin\n$mark\n```",
            "~~~\r\n$mark\r\n~~~", "> ```\n> $mark\n> ```", "    $mark", "\\$mark", "<!--\n$mark\n-->")
        val samples = hidden.joinToString("\r\n")
        assertTrue(assistantImages(samples).isEmpty())
        val next = "![第二张](<$webp> \"可放大\")"
        val mixed = "$samples\r\n开始$mark 中间$next 再次$mark 结束"
        assertEquals(listOf(png, webp), assistantImages(mixed))
        assertEquals("$samples\r\n开始 中间$next 再次 结束", removeAssistantImageMarkup(mixed, listOf(png)))
        assertEquals("$samples\r\n开始 中间 再次 结束", removeAssistantImageMarkup(mixed, assistantImages(mixed)))
        assertSame(mixed, removeAssistantImageMarkup(mixed, listOf(jpg)))
    }

    @Test fun unfinishedAndMalformedMarkupIsLeftAsSourceText() {
        for (text in listOf("![]($png", "![](<$png)", "![]($png>)", "![]($png?download)",
            "```\n$mark", "[图片]($png)", "![alt](https://example.org/img.png)", "![x](file:///tmp/test.png)")) {
            assertTrue(text, assistantImages(text).isEmpty())
            assertSame(text, removeAssistantImageMarkup(text, listOf(png)))
        }
    }
}
