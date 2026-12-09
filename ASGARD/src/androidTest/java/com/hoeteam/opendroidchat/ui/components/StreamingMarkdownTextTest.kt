package com.hoeteam.opendroidchat.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
class StreamingMarkdownTextTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun rendersAConsistentStructuredMarkdownOutline() {
        val source = """
            # Project overview

            A readable introduction with **important emphasis**.

            ## Core features

            - Selectable response text
            - Copyable code blocks

            > Important note: model providers still enforce their own limits.

            | Area | Status |
            | --- | --- |
            | Headings | Ready |
            | Tables | Verified |

            The table is complete.
        """.trimIndent()

        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    MarkdownText(markdown = source, streamKey = "structured-outline")
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Project overview").assertExists()
        composeRule.onNodeWithText("Core features").assertExists()
        composeRule.onNodeWithText("Selectable response text").assertExists()
        composeRule.onNodeWithText("Important note: model providers still enforce their own limits.").assertExists()
        // Renderer 0.46.0 preserves cell whitespace in its BasicText semantics, so
        // verify visible cell content by substring and the table's public collection semantics.
        composeRule.onNodeWithText("Tables", substring = true, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("Verified", substring = true, useUnmergedTree = true).assertExists()
        composeRule.onNode(
            SemanticsMatcher.expectValue(
                SemanticsProperties.CollectionInfo,
                CollectionInfo(rowCount = 3, columnCount = 2)
            ),
            useUnmergedTree = true
        ).assertExists()
        composeRule.onNodeWithText("The table is complete.").assertExists()
    }


    @Test
    fun deepSeekHeadingProfileMatchesLargeTitleSpacingHierarchy() {
        val profile = mutableStateOf(MarkdownHeadingSpacingProfile.DEFAULT)
        val markdown = """
            Paragraph before the main title.

            # DeepSeek main title

            Body immediately after the main title.

            ## DeepSeek section title

            Body immediately after the section title.

            ### DeepSeek subsection title

            Body immediately after the subsection title.
        """.trimIndent()

        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    MarkdownText(
                        markdown = markdown,
                        headingSpacingProfile = profile.value,
                        streamKey = "deepseek-heading-profile"
                    )
                }
            }
        }
        composeRule.waitForIdle()

        fun gaps(title: String, beforeText: String, afterText: String): Pair<Float, Float> {
            val before = composeRule.onNodeWithText(beforeText)
                .fetchSemanticsNode().boundsInRoot
            val heading = composeRule.onNodeWithText(title)
                .fetchSemanticsNode().boundsInRoot
            val after = composeRule.onNodeWithText(afterText)
                .fetchSemanticsNode().boundsInRoot
            return (heading.top - before.bottom) to (after.top - heading.bottom)
        }

        val defaultH1 = gaps(
            "DeepSeek main title",
            "Paragraph before the main title.",
            "Body immediately after the main title."
        )

        composeRule.runOnIdle {
            profile.value = MarkdownHeadingSpacingProfile.DEEPSEEK
        }
        composeRule.waitForIdle()

        val h1 = gaps(
            "DeepSeek main title",
            "Paragraph before the main title.",
            "Body immediately after the main title."
        )
        val h2 = gaps(
            "DeepSeek section title",
            "Body immediately after the main title.",
            "Body immediately after the section title."
        )
        val h3 = gaps(
            "DeepSeek subsection title",
            "Body immediately after the section title.",
            "Body immediately after the subsection title."
        )
        val pxPerDp = with(composeRule.density) { 1.dp.toPx() }

        assertTrue(
            "DeepSeek H1 should gain a substantial lead-in compared with the neutral default",
            h1.first - defaultH1.first >= 32f * pxPerDp
        )
        assertTrue("DeepSeek H1 lead-in should be about three times its following gap, matching the reference rhythm (before=${h1.first}px, after=${h1.second}px)", h1.first >= h1.second * 3f)
        assertTrue("DeepSeek H2 keeps a clear 2:1 title-to-body gap (before=${h2.first}px, after=${h2.second}px)", h2.first >= h2.second * 2f)
        assertTrue("Large H1 spacing is stronger than H2", h1.first > h2.first)
        assertTrue("H2 spacing is stronger than H3", h2.first > h3.first)
        assertTrue("The paragraph following H1 remains visually attached (after=${h1.second}px / ${h1.second / pxPerDp}dp; limit=20dp; before=${h1.first}px / ${h1.first / pxPerDp}dp)", h1.second < 20f * pxPerDp)
    }

    @Test
    fun allMarkdownHeadingLevelsAndSetextUseAsymmetricSpacing() {
        val sections = listOf(
            Triple("H1", "# Heading H1", "Paragraph before H1."),
            Triple("H2", "## Heading H2", "Paragraph before H2."),
            Triple("H3", "### Heading H3", "Paragraph before H3."),
            Triple("H4", "#### Heading H4", "Paragraph before H4."),
            Triple("H5", "##### Heading H5", "Paragraph before H5."),
            Triple("H6", "###### Heading H6", "Paragraph before H6."),
            Triple("Setext H1", "Setext Heading H1\n===============", "Paragraph before Setext H1."),
            Triple("Setext H2", "Setext Heading H2\n---------------", "Paragraph before Setext H2.")
        )
        val markdown = buildList {
            sections.forEach { (name, heading, before) ->
                add(before)
                add(heading)
                add("Paragraph after $name.")
            }
        }.joinToString("\n\n")

        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    MarkdownText(markdown = markdown, streamKey = "all-heading-spacing")
                }
            }
        }
        composeRule.waitForIdle()

        sections.forEach { (name, _, beforeText) ->
            val before = composeRule.onNodeWithText(beforeText)
                .fetchSemanticsNode().boundsInRoot
            val headingText = if (name.startsWith("Setext ")) {
                "Setext Heading ${name.substringAfter(' ')}"
            } else {
                "Heading $name"
            }
            val heading = composeRule.onNodeWithText(headingText)
                .fetchSemanticsNode().boundsInRoot
            val after = composeRule.onNodeWithText("Paragraph after $name.")
                .fetchSemanticsNode().boundsInRoot

            val gapBefore = heading.top - before.bottom
            val gapAfter = after.top - heading.bottom
            assertTrue(
                "$name should be separated more from the preceding paragraph than from its own body",
                gapBefore > gapAfter
            )
            assertTrue(
                "$name should keep its following paragraph visually attached",
                gapBefore - gapAfter >= with(composeRule.density) { 8.dp.toPx() }
            )
        }
    }

    @Test
    fun appendsStreamingMarkdownAndPreservesAnIncompleteCodeFence() {
        val source = mutableStateOf("")
        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    MarkdownText(
                        markdown = source.value,
                        streamKey = "assistant-101"
                    )
                }
            }
        }

        val fence = "\u0060\u0060\u0060"
        val chunks = listOf(
            "# Streaming response\n\n",
            "The renderer should keep prior paragraphs stable.\n\n",
            fence + "kotlin\n",
            "val answer = 42\n",
            "val label = \"ready\"\n",
            fence + "\n\n",
            "The final paragraph arrives after the code fence."
        )

        chunks.take(2).forEach { chunk ->
            composeRule.runOnIdle { source.value += chunk }
            composeRule.waitForIdle()
        }
        val stableParagraphTop = composeRule.onNodeWithText(
            "The renderer should keep prior paragraphs stable."
        ).fetchSemanticsNode().boundsInRoot.top

        chunks.drop(2).forEach { chunk ->
            composeRule.runOnIdle { source.value += chunk }
            composeRule.waitForIdle()
        }
        val stableParagraphTopAfterFenceCompletion = composeRule.onNodeWithText(
            "The renderer should keep prior paragraphs stable."
        ).fetchSemanticsNode().boundsInRoot.top
        assertEquals(
            "Completing a later Markdown code fence must not move an already-rendered paragraph",
            stableParagraphTop,
            stableParagraphTopAfterFenceCompletion,
            0.5f
        )

        composeRule.onNodeWithText("Streaming response").assertExists()
        composeRule.onNodeWithText("The renderer should keep prior paragraphs stable.").assertExists()
        composeRule.onNodeWithText("The final paragraph arrives after the code fence.").assertExists()
    }

    @Test
    fun rendersHeadingsStrongEmphasisAndListItems() {
        val source = mutableStateOf("")
        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    MarkdownText(markdown = source.value, streamKey = "markdown-structure")
                }
            }
        }

        composeRule.runOnIdle {
            source.value = "# 阅读标题\n\n普通正文包含 **重点内容**。\n\n- 第一条内容\n- 第二条内容"
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("阅读标题").assertExists()
        composeRule.onNodeWithText("普通正文包含", substring = true).assertExists()
        composeRule.onNodeWithText("重点内容", substring = true).assertExists()
        composeRule.onNodeWithText("第一条内容", substring = true).assertExists()
        composeRule.onNodeWithText("第二条内容", substring = true).assertExists()
    }

    @Test
    fun replacesParserStateWhenContentIsNotAnAppend() {
        val source = mutableStateOf("# Original response\n\nOriginal body.")
        val streamKey = mutableStateOf<Any>("assistant-202")
        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    MarkdownText(
                        markdown = source.value,
                        streamKey = streamKey.value
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Original response").assertExists()

        composeRule.runOnIdle {
            source.value = "# Replacement response\n\nReplacement body."
            streamKey.value = "assistant-203"
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Replacement response").assertExists()
        composeRule.onNodeWithText("Replacement body.").assertExists()
        composeRule.onNodeWithText("Original body.").assertDoesNotExist()
    }

    @Test
    fun resetsParserWhenCurrentMessageTextIsTruncatedForAToolSegment() {
        val source = mutableStateOf("Text before tool execution.")
        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    MarkdownText(
                        markdown = source.value,
                        streamKey = "assistant-404"
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Text before tool execution.").assertExists()

        composeRule.runOnIdle { source.value = "" }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            source.value = "New text after the tool call."
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("New text after the tool call.").assertExists()
        composeRule.onNodeWithText("Text before tool execution.").assertDoesNotExist()
    }

    @Test
    fun retainsProfessionalUnicodeAndFormulaSourceAcrossMarkdownRendering() {
        val source = """
            Greek: α β γ Δ Ω φ

            Relations: ≤ ≥ ≠ ≈ ∝ ∂ ∇ √ ∫ ∬ ∮ ∑ ∏ ∞

            Sets and logic: ∈ ∉ ⊂ ⊆ ∪ ∩ ∅ ∀ ∃ ∧ ∨ ¬ ⊢ ⊨

            Arrows and scripts: → ↔ ⇒ ⇔ ↦ ↑ ↓ x² y₃ H₂O CO₂ m·s⁻²

            Units and symbols: Ω μF °C ℃ Å eV

            CJK punctuation: 中文标点：，。；：、

            Combining sequence: é

            ZWJ sequence: 👩‍🔬

            Inline formula source: `\frac{a}{b} + \sqrt{x}`

            ```latex
            \int_0^1 x^2 dx = \frac{1}{3}
            \nabla \cdot E = \frac{\rho}{\varepsilon_0}
            ```
        """.trimIndent()

        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    MarkdownText(
                        markdown = source,
                        modifier = Modifier.width(320.dp).testTag("professional_symbol_fixture"),
                        streamKey = "professional-symbol-fixture"
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val expectedFragments = listOf(
            "α β γ Δ Ω φ",
            "≤ ≥ ≠ ≈ ∝ ∂ ∇ √ ∫ ∬ ∮ ∑ ∏ ∞",
            "∈ ∉ ⊂ ⊆ ∪ ∩ ∅ ∀ ∃ ∧ ∨ ¬ ⊢ ⊨",
            "→ ↔ ⇒ ⇔ ↦ ↑ ↓ x² y₃ H₂O CO₂ m·s⁻²",
            "Ω μF °C ℃ Å eV",
            "中文标点：，。；：、",
            "é",
            "👩‍🔬",
            "\\frac{a}{b} + \\sqrt{x}",
            "\\int_0^1 x^2 dx = \\frac{1}{3}",
            "\\nabla \\cdot E = \\frac{\\rho}{\\varepsilon_0}"
        )
        expectedFragments.forEach { fragment ->
            composeRule.onNodeWithText(
                fragment,
                substring = true,
                useUnmergedTree = true
            ).assertExists()
        }
        composeRule.onNodeWithTag("professional_symbol_fixture").assertWidthIsEqualTo(320.dp)
    }


    @Test
    fun rendersStreamingInlineAndBlockLatexWithAccessibleMathSemantics() {
        val source = mutableStateOf("")
        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    MarkdownText(
                        markdown = source.value,
                        streamKey = "streaming-latex-math"
                    )
                }
            }
        }

        val chunks = listOf(
            "Inline math: ",
            "\$",
            "\\frac{a}{b}",
            "\$",
            " is rendered in the paragraph.\n\n",
            "\$\$\n",
            "\\sum_{i=1}^{n} i = \\frac{n(n+1)}{2}",
            "\n\$\$\n\n",
            "The integral also renders: ",
            "\$\$\n",
            "\\int_{-\\infty}^{\\infty} e^{-x^2} \\, dx = \\sqrt{\\pi}",
            "\n\$\$\n\n",
            "The response continues after the block formula."
        )
        chunks.forEach { chunk ->
            composeRule.runOnIdle { source.value += chunk }
            composeRule.waitForIdle()
        }

        composeRule.onNodeWithText("Inline math:", substring = true).assertExists()
        composeRule.onNodeWithText("is rendered in the paragraph.", substring = true).assertExists()
        composeRule.onAllNodesWithTag("latex_inline_renderer", useUnmergedTree = true)
            .assertCountEquals(1)
        composeRule.onNodeWithText("The response continues after the block formula.").assertExists()
        composeRule.onAllNodesWithTag("message_markdown_block_math")
            .assertCountEquals(2)
        composeRule.onNodeWithText("The integral also renders:", substring = true).assertExists()
        val renderedMathNodes = composeRule.onAllNodesWithTag(
            "latex_block_renderer",
            useUnmergedTree = true
        ).fetchSemanticsNodes()
        assertEquals("Both display formulas must enter the LaTeX renderer", 2, renderedMathNodes.size)
        renderedMathNodes.forEach { mathNode ->
            val descriptions = collectContentDescriptions(mathNode)
            assertTrue(
                "The LaTeX renderer's descendant Canvas must expose a TalkBack content description",
                descriptions.isNotEmpty()
            )
            assertTrue(
                "Rendered display math description must not be blank",
                descriptions.any { it.isNotBlank() }
            )
        }
    }



    private fun collectContentDescriptions(
        node: androidx.compose.ui.semantics.SemanticsNode
    ): List<String> {
        val ownDescriptions = if (node.config.contains(SemanticsProperties.ContentDescription)) {
            node.config[SemanticsProperties.ContentDescription]
        } else {
            emptyList()
        }
        return ownDescriptions + node.children.flatMap(::collectContentDescriptions)
    }

    @Test
    fun rendersBlockMathNestedInsideParagraphAndRetainsTextOnBothSides() {
        val source = "Before **bold** text \$\$x + y\$\$ and *italic* after."

        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    MarkdownText(markdown = source, streamKey = "block-math-inline-paragraph")
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Before", substring = true).assertExists()
        composeRule.onNodeWithText("after.", substring = true).assertExists()
        composeRule.onNodeWithTag("message_markdown_block_math").assertExists()
        composeRule.onNodeWithTag("latex_block_renderer", useUnmergedTree = true).assertExists()
    }

    @Test
    fun rendersComplexIntegralMatrixAndProbabilityFormulasInDarkTheme() {
        val formulaBlocks = listOf(
            "Gaussian integral:" to "\\int_{-\\infty}^{\\infty} e^{-x^2} \\, dx = \\sqrt{\\pi}",
            "Divergence theorem:" to "\\iiint_V \\nabla \\cdot \\mathbf{F} \\, dV = \\iint_{\\partial V} \\mathbf{F} \\cdot \\mathbf{n} \\, dS",
            "Matrix:" to "A = \\begin{bmatrix} 1 & 2 \\\\ 3 & 4 \\end{bmatrix}",
            "Conditional probability:" to "P(A \\mid B) = \\frac{P(B \\mid A)P(A)}{P(B)}"
        )
        val source = formulaBlocks.joinToString("\n\n") { (heading, formula) ->
            "$heading\n\n\$\$\n$formula\n\$\$"
        }

        composeRule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Column(Modifier.fillMaxSize().width(320.dp)) {
                    MarkdownText(
                        markdown = source,
                        streamKey = "complex-latex-dark-catalogue"
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Gaussian integral:").assertExists()
        composeRule.onNodeWithText("Divergence theorem:").assertExists()
        composeRule.onNodeWithText("Matrix:").assertExists()
        composeRule.onNodeWithText("Conditional probability:").assertExists()
        composeRule.onAllNodesWithTag("latex_block_renderer", useUnmergedTree = true)
            .assertCountEquals(4)
    }

    @Test
    fun handlesManyIncrementalParagraphUpdates() {
        val source = mutableStateOf("")
        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    MarkdownText(
                        markdown = source.value,
                        streamKey = "assistant-303"
                    )
                }
            }
        }

        repeat(24) { index ->
            composeRule.runOnIdle {
                source.value += "Paragraph $index contains stable output and more detail.\n\n"
            }
            composeRule.waitForIdle()
        }

        composeRule.onNodeWithText("Paragraph 0 contains stable output and more detail.").assertExists()
        composeRule.onNodeWithText("Paragraph 23 contains stable output and more detail.").assertExists()
    }
}
