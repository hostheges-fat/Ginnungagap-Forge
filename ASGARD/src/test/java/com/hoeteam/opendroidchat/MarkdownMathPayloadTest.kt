package com.hoeteam.opendroidchat

import com.hoeteam.opendroidchat.ui.components.blockMathPayload
import com.hoeteam.opendroidchat.ui.components.inlineMathPayload
import com.hoeteam.opendroidchat.ui.components.MarkdownParagraphPart
import com.hoeteam.opendroidchat.ui.components.splitParagraphAtBlockMath
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownMathPayloadTest {
    @Test
    fun stripsOnlyExpectedInlineMathDelimiters() {
        assertEquals("\\frac{a}{b}", inlineMathPayload("\$\\frac{a}{b}\$"))
        assertEquals("x + y", inlineMathPayload("x + y"))
        assertEquals("100 dollars", inlineMathPayload("100 dollars"))
        assertEquals("\\sqrt{x}", inlineMathPayload("  \$\\sqrt{x}\$  "))
    }

    @Test
    fun stripsMultilineBlockMathDelimitersAndWhitespace() {
        assertEquals(
            "\\sum_{i=1}^{n} i",
            blockMathPayload("\$\$\n\\sum_{i=1}^{n} i\n\$\$")
        )
        assertEquals("x = y", blockMathPayload("x = y"))
        assertEquals("\\int_0^1 x\\,dx", blockMathPayload("\$\$\n\\int_0^1 x\\,dx\n\$\$"))
    }

    @Test
    fun splitsGfmBlockMathOutOfParagraphAndPreservesSurroundingMarkdownRuns() {
        val source = "Before **bold** text \$\$x + y\$\$ and *italic* after."
        val document = MarkdownParser(GFMFlavourDescriptor())
            .buildMarkdownTreeFromString(source)
        val paragraph = document.children.first { it.type == MarkdownElementTypes.PARAGRAPH }

        assertTrue(
            "The GFM parser should represent display math as a paragraph child",
            paragraph.children.any { it.type == GFMElementTypes.BLOCK_MATH }
        )

        val parts = splitParagraphAtBlockMath(paragraph, source)
        assertEquals(3, parts.size)
        assertTrue(parts[0] is MarkdownParagraphPart.Text)
        assertTrue(parts[1] is MarkdownParagraphPart.BlockMath)
        assertTrue(parts[2] is MarkdownParagraphPart.Text)
        assertEquals(
            "Before **bold** text ",
            (parts[0] as MarkdownParagraphPart.Text).node.getTextInNode(source).toString()
        )
        assertEquals(
            "\$\$x + y\$\$",
            (parts[1] as MarkdownParagraphPart.BlockMath).node.getTextInNode(source).toString()
        )
        assertEquals(
            " and *italic* after.",
            (parts[2] as MarkdownParagraphPart.Text).node.getTextInNode(source).toString()
        )
    }



    @Test
    fun parsesFourSeparateMultilineDisplayMathBlocks() {
        val formulaBlocks = listOf(
            "Gaussian integral:" to "\\int_{-\\infty}^{\\infty} e^{-x^2} \\, dx = \\sqrt{\\pi}",
            "Divergence theorem:" to "\\iiint_V \\nabla \\cdot \\mathbf{F} \\, dV = \\iint_{\\partial V} \\mathbf{F} \\cdot \\mathbf{n} \\, dS",
            "Matrix:" to "A = \\begin{bmatrix} 1 & 2 \\\\ 3 & 4 \\end{bmatrix}",
            "Conditional probability:" to "P(A \\mid B) = \\frac{P(B \\mid A)P(A)}{P(B)}"
        )
        val source = formulaBlocks.joinToString("\n\n") { (heading, formula) ->
            "$heading\n\n\$\$\n$formula\n\$\$"
        }
        val document = MarkdownParser(GFMFlavourDescriptor())
            .buildMarkdownTreeFromString(source)
        val formulaParagraphs = document.children.filter { paragraph ->
            paragraph.type == MarkdownElementTypes.PARAGRAPH &&
                paragraph.children.any { it.type == GFMElementTypes.BLOCK_MATH }
        }

        assertEquals("Each valid multiline formula must parse as a block-math child", 4, formulaParagraphs.size)
        formulaParagraphs.forEach { paragraph ->
            val mathParts = splitParagraphAtBlockMath(paragraph, source)
                .filterIsInstance<MarkdownParagraphPart.BlockMath>()
            assertEquals(1, mathParts.size)
        }
    }
}
