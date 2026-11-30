package app.teadroid.ui

import app.teadroid.ui.common.Md
import app.teadroid.ui.common.isBadge
import app.teadroid.ui.common.parseMarkdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownParseTest {
    private fun images(src: String) = parseMarkdown(src).filterIsInstance<Md.Images>()

    @Test
    fun consecutiveBadgeLinesFlowIntoOneBlock() {
        val md = """
            [![Build](https://img.shields.io/github/actions/workflow/status/a/b/ci.yml)](https://ci.example/a/b)
            [![License](https://img.shields.io/badge/license-MIT-green)](https://opensource.org/MIT)
            ![Version](https://img.shields.io/badge/version-1.0-blue)
        """.trimIndent()
        val blocks = images(md)
        assertEquals(1, blocks.size)
        val items = blocks.single().items
        assertEquals(3, items.size)
        assertTrue(items.all { isBadge(it) })
        assertEquals("https://ci.example/a/b", items[0].href)
        assertNull(items[2].href)
    }

    @Test
    fun htmlLogoKeepsRequestedWidthAndIsNotABadge() {
        val md = """
            <p align="center">
              <img src="docs/logo.svg" width="128" alt="logo">
            </p>
            <p align="center">
              <a href="https://x.dev"><img src="https://img.shields.io/badge/a-b-blue" alt="b"></a>
              <img src="https://img.shields.io/badge/c-d-red" alt="d">
            </p>
        """.trimIndent()
        val blocks = images(md)
        // the wrapper <p> lines don't break the run, so the logo and badges flow as one block
        val items = blocks.flatMap { it.items }
        assertEquals(3, items.size)
        assertEquals(128, items[0].width)
        assertFalse(isBadge(items[0]))
        assertTrue(isBadge(items[1]) && isBadge(items[2]))
        assertEquals("https://x.dev", items[1].href)
    }

    @Test
    fun percentWidthIsIgnoredAndBlankLineSeparatesBlocks() {
        val md = "<img src=\"shot.png\" width=\"100%\">\n\n![Second](other.png)"
        val blocks = images(md)
        assertEquals(2, blocks.size)
        assertNull(blocks[0].items.single().width)
    }

    @Test
    fun textWithInlineBadgeIsAParagraph() {
        val blocks = parseMarkdown("My project ![b](https://img.shields.io/badge/x-y-green) is great")
        assertTrue(blocks.single() is Md.Para)
    }
}
