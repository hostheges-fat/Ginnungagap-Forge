/*
OpenDroidChat Markdown Text Component
Copyright (C) 2025-2026 HOE Team. All rights reserved.
The source code is open-sourced under the MIT License.
*/
package com.hoeteam.opendroidchat.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.runtime.collectAsState
import com.hrm.latex.renderer.LatexAutoWrap
import com.hrm.latex.renderer.measure.rememberLatexMeasurer
import com.hrm.latex.renderer.model.LatexConfig
import com.hrm.latex.renderer.model.LatexTheme
import com.mikepenz.markdown.compose.MarkdownElement
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownText as RendererMarkdownText
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.model.markdownInlineContent
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.CompositeASTNode
import org.intellij.markdown.ast.LeafASTNode
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import com.hoeteam.opendroidchat.data.StreamingTextBuffer
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.testTag
import com.mikepenz.markdown.coil3.Coil3ImageTransformerImpl
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownHighlightedCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownHighlightedCodeFence
import com.mikepenz.markdown.compose.elements.MarkdownParagraph
import com.mikepenz.markdown.compose.elements.MarkdownHeader
import com.mikepenz.markdown.compose.elements.MarkdownTable
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.StreamingMarkdownState
import com.mikepenz.markdown.model.rememberStreamingMarkdownState
import dev.snipme.highlights.Highlights
import dev.snipme.highlights.model.SyntaxThemes
import org.intellij.markdown.MarkdownTokenTypes

enum class MarkdownHeadingSpacingProfile {
    DEFAULT,
    DEEPSEEK
}

private fun headingPadding(
    profile: MarkdownHeadingSpacingProfile,
    level: Int
): PaddingValues {
    val (top, bottom) = when (profile) {
        MarkdownHeadingSpacingProfile.DEFAULT -> when (level) {
            1 -> 26.dp to 1.dp
            2 -> 24.dp to 1.dp
            3 -> 22.dp to 1.dp
            4 -> 20.dp to 1.dp
            5 -> 18.dp to 1.dp
            else -> 16.dp to 1.dp
        }
        MarkdownHeadingSpacingProfile.DEEPSEEK -> when (level) {
            1 -> 72.dp to 10.dp
            2 -> 52.dp to 10.dp
            3 -> 36.dp to 8.dp
            4 -> 28.dp to 6.dp
            5 -> 22.dp to 4.dp
            else -> 18.dp to 3.dp
        }
    }
    return PaddingValues(top = top, bottom = bottom)
}

/**
 * Message Markdown renderer backed by the renderer library's append-only streaming API.
 *
 * The library keeps stable Markdown AST nodes and reparses only the unfinished tail when a
 * new chunk arrives. This avoids rebuilding the entire document on every LLM update.
 *
 * The component detects non-append updates (for example, when a message is replaced) and
 * creates a fresh parser state. [streamKey] ties that state to the owning message/segment.
 */
@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    textColor: Color = MaterialTheme.colorScheme.onSurface,
    baseStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    streamKey: Any = Unit,
    liveBuffer: StreamingTextBuffer? = null,
    liveRevision: Int = 0,
    useBaseTypography: Boolean = false,
    headingSpacingProfile: MarkdownHeadingSpacingProfile = MarkdownHeadingSpacingProfile.DEFAULT,
    selectable: Boolean = true,
    onBlockLongPress: ((Offset, LayoutCoordinates, () -> Unit) -> Unit)? = null
) {
    // The caller's Typography token is authoritative. Do not silently override
    // bodyLarge here: doing so made Type.kt changes ineffective at 100% scale.
    // This also preserves the system font scale and any caller-specific text size.
    val readingStyle = baseStyle
    val quoteStyle = if (useBaseTypography) {
        readingStyle
    } else {
        readingStyle.copy(fontSize = 16.sp, lineHeight = 26.sp)
    }
    val codeStyle = if (useBaseTypography) {
        readingStyle.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
    } else {
        readingStyle.copy(
            fontSize = 15.sp,
            lineHeight = 23.sp,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
        )
    }
    val inlineCodeStyle = if (useBaseTypography) {
        readingStyle.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
    } else {
        readingStyle.copy(
            fontSize = 15.sp,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
        )
    }
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val highlightsBuilder = remember(isDark) {
        Highlights.Builder().theme(SyntaxThemes.atom(darkMode = isDark))
    }
    val currentBlockLongPress = rememberUpdatedState(onBlockLongPress)
    val dispatchBlockLongPress = remember {
        { offset: Offset, coordinates: LayoutCoordinates, selectAll: () -> Unit ->
            currentBlockLongPress.value?.invoke(offset, coordinates, selectAll)
            Unit
        }
    }

    // Compose-native math layer: keep the existing append-only Markdown parser and
    // replace only its GFM math nodes. Unsupported formulas fall back to their source.
    val latexTheme = LatexTheme.material3()
    val latexConfig = remember(readingStyle.fontSize, latexTheme) {
        LatexConfig(
            fontSize = readingStyle.fontSize,
            theme = latexTheme,
            accessibilityEnabled = true
        )
    }
    val latexMeasurer = rememberLatexMeasurer(latexConfig)
    val components = remember(highlightsBuilder, selectable, latexConfig, latexMeasurer, isDark, headingSpacingProfile) {
        var componentSet: MarkdownComponents? = null
        componentSet = markdownComponents(
            paragraph = { model ->
                val containsBlockMath = model.node.children.any {
                    it.type == GFMElementTypes.BLOCK_MATH
                }
                if (!containsBlockMath) {
                    SelectableMessageBlock(
                        selectable = selectable,
                        onLongPress = dispatchBlockLongPress,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        MarkdownParagraph(
                            content = model.content,
                            node = model.node,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            style = model.typography.paragraph
                        )
                    }
                } else {
                    // JetBrains GFM represents $...$ as a BLOCK_MATH child inside a
                    // PARAGRAPH. The renderer dispatches the paragraph as one component,
                    // so a custom BLOCK_MATH component is never reached here. Split the
                    // paragraph around block nodes to keep inline Markdown formatting
                    // intact while sending each display formula to the LaTeX renderer.
                    val parts = remember(model.node) {
                        splitParagraphAtBlockMath(model.node, model.content)
                    }
                    Column(Modifier.fillMaxWidth()) {
                        parts.forEach { part ->
                            when (part) {
                                is MarkdownParagraphPart.Text -> {
                                    SelectableMessageBlock(
                                        selectable = selectable,
                                        onLongPress = dispatchBlockLongPress,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        MarkdownParagraph(
                                            content = model.content,
                                            node = part.node,
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                            style = model.typography.paragraph
                                        )
                                    }
                                }
                                is MarkdownParagraphPart.BlockMath -> {
                                    val rawSource = part.node.getTextInNode(model.content).toString()
                                    val formula = blockMathPayload(rawSource)
                                    SelectableMessageBlock(
                                        selectable = selectable,
                                        onLongPress = dispatchBlockLongPress,
                                        modifier = Modifier.fillMaxWidth().testTag("message_markdown_block_math")
                                    ) {
                                        if (latexMeasurer.measure(formula, latexConfig, isDark) != null) {
                                            LatexAutoWrap(
                                                latex = formula,
                                                modifier = Modifier.fillMaxWidth().testTag("latex_block_renderer"),
                                                config = latexConfig,
                                                isDarkTheme = isDark
                                            )
                                        } else {
                                            RendererMarkdownText(
                                                content = model.content,
                                                node = part.node,
                                                style = model.typography.text
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            heading1 = { model ->
                SelectableMessageBlock(selectable = selectable, onLongPress = dispatchBlockLongPress) {
                    Column(Modifier.fillMaxWidth().padding(headingPadding(headingSpacingProfile, 1))) {
                        MarkdownHeader(model.content, model.node, style = model.typography.h1)
                    }
                }
            },
            heading2 = { model ->
                SelectableMessageBlock(selectable = selectable, onLongPress = dispatchBlockLongPress) {
                    Column(Modifier.fillMaxWidth().padding(headingPadding(headingSpacingProfile, 2))) {
                        MarkdownHeader(model.content, model.node, style = model.typography.h2)
                    }
                }
            },
            heading3 = { model ->
                SelectableMessageBlock(selectable = selectable, onLongPress = dispatchBlockLongPress) {
                    Column(Modifier.fillMaxWidth().padding(headingPadding(headingSpacingProfile, 3))) {
                        MarkdownHeader(model.content, model.node, style = model.typography.h3)
                    }
                }
            },
            heading4 = { model ->
                SelectableMessageBlock(selectable = selectable, onLongPress = dispatchBlockLongPress) {
                    Column(Modifier.fillMaxWidth().padding(headingPadding(headingSpacingProfile, 4))) {
                        MarkdownHeader(model.content, model.node, style = model.typography.h4)
                    }
                }
            },
            heading5 = { model ->
                SelectableMessageBlock(selectable = selectable, onLongPress = dispatchBlockLongPress) {
                    Column(Modifier.fillMaxWidth().padding(headingPadding(headingSpacingProfile, 5))) {
                        MarkdownHeader(model.content, model.node, style = model.typography.h5)
                    }
                }
            },
            heading6 = { model ->
                SelectableMessageBlock(selectable = selectable, onLongPress = dispatchBlockLongPress) {
                    Column(Modifier.fillMaxWidth().padding(headingPadding(headingSpacingProfile, 6))) {
                        MarkdownHeader(model.content, model.node, style = model.typography.h6)
                    }
                }
            },
            setextHeading1 = { model ->
                SelectableMessageBlock(selectable = selectable, onLongPress = dispatchBlockLongPress) {
                    Column(Modifier.fillMaxWidth().padding(headingPadding(headingSpacingProfile, 1))) {
                        MarkdownHeader(
                            model.content,
                            model.node,
                            style = model.typography.h1,
                            contentChildType = MarkdownTokenTypes.SETEXT_CONTENT
                        )
                    }
                }
            },
            setextHeading2 = { model ->
                SelectableMessageBlock(selectable = selectable, onLongPress = dispatchBlockLongPress) {
                    Column(Modifier.fillMaxWidth().padding(headingPadding(headingSpacingProfile, 2))) {
                        MarkdownHeader(
                            model.content,
                            model.node,
                            style = model.typography.h2,
                            contentChildType = MarkdownTokenTypes.SETEXT_CONTENT
                        )
                    }
                }
            },
            table = { model ->
                SelectableMessageBlock(
                    selectable = selectable,
                    onLongPress = dispatchBlockLongPress,
                    modifier = Modifier.fillMaxWidth().testTag("message_markdown_table")
                ) {
                    MarkdownTable(
                        content = model.content,
                        node = model.node,
                        style = model.typography.table
                    )
                }
            },
            codeBlock = { model ->
                SelectableMessageBlock(selectable = selectable, onLongPress = dispatchBlockLongPress) {
                    MarkdownHighlightedCodeBlock(
                        content = model.content,
                        node = model.node,
                        highlightsBuilder = highlightsBuilder
                    )
                }
            },
            codeFence = { model ->
                SelectableMessageBlock(selectable = selectable, onLongPress = dispatchBlockLongPress) {
                    MarkdownHighlightedCodeFence(
                        content = model.content,
                        node = model.node,
                        highlightsBuilder = highlightsBuilder
                    )
                }
            },
            custom = { type, model ->
                if (type == GFMElementTypes.BLOCK_MATH) {
                    val rawSource = model.node.getTextInNode(model.content).toString()
                    val formula = blockMathPayload(rawSource)
                    SelectableMessageBlock(
                        selectable = selectable,
                        onLongPress = dispatchBlockLongPress,
                        modifier = Modifier.fillMaxWidth().testTag("message_markdown_block_math")
                    ) {
                        if (latexMeasurer.measure(formula, latexConfig, isDark) != null) {
                            LatexAutoWrap(
                                latex = formula,
                                modifier = Modifier.fillMaxWidth().testTag("latex_block_renderer"),
                                config = latexConfig,
                                isDarkTheme = isDark
                            )
                        } else {
                            RendererMarkdownText(
                                content = model.content,
                                node = model.node,
                                style = model.typography.text
                            )
                        }
                    }
                } else {
                    model.node.children.forEach { child ->
                        MarkdownElement(
                            node = child,
                            components = requireNotNull(componentSet),
                            content = model.content,
                            includeSpacer = false
                        )
                    }
                }
            }
        )
        requireNotNull(componentSet)
    }

    var generation by remember(streamKey) { mutableIntStateOf(0) }

    key(streamKey, generation) {
        val streamingState: StreamingMarkdownState = rememberStreamingMarkdownState()
        val streamingSnapshot by streamingState.snapshot.collectAsState()
        val streamingSource = streamingState.content.toString()
        val inlineMathNodes = remember(streamingSnapshot, streamingSource) {
            collectInlineMathNodes(streamingSnapshot)
        }
        val inlineMathMap = remember(
            inlineMathNodes,
            streamingSource,
            latexConfig,
            latexMeasurer,
            isDark
        ) {
            buildMap {
                inlineMathNodes.forEach { node ->
                    val rawSource = node.getTextInNode(streamingSource).toString()
                    val formula = inlineMathPayload(rawSource)
                    val content = latexMeasurer.inlineContent(
                        latex = formula,
                        config = latexConfig,
                        isDarkTheme = isDark
                    )
                    if (content != null) {
                        put(
                            inlineMathContentId(node),
                            InlineTextContent(content.placeholder) { alternateText ->
                                Box(modifier = Modifier.testTag("latex_inline_renderer")) {
                                    content.children(alternateText)
                                }
                            }
                        )
                    }
                }
            }
        }
        val mathAnnotator = remember {
            markdownAnnotator(annotate = { source, child ->
                if (child.type == GFMElementTypes.INLINE_MATH) {
                    appendInlineContent(inlineMathContentId(child), child.getTextInNode(source).toString())
                    true
                } else {
                    false
                }
            })
        }
        val mathInlineContent = markdownInlineContent(inlineMathMap)
        var appendedLength by remember { mutableIntStateOf(0) }

        LaunchedEffect(markdown, liveBuffer, liveRevision, streamingState) {
            // While a message is live, read only the suffix after appendedLength.
            // The full markdown String is materialized once by the ViewModel at finalization.
            val currentLength = liveBuffer?.length() ?: markdown.length
            if (currentLength < appendedLength) {
                generation += 1
                return@LaunchedEffect
            }

            if (liveBuffer != null) {
                if (currentLength > appendedLength) {
                    streamingState.append(liveBuffer.readDelta(appendedLength))
                    appendedLength = currentLength
                }
            } else if (markdown.length > appendedLength) {
                // Final snapshot is equal to the buffer length already consumed; this
                // branch also supports ordinary, non-streaming historical messages.
                streamingState.append(markdown.substring(appendedLength))
                appendedLength = markdown.length
            }
        }

        Markdown(
            streamingMarkdownState = streamingState,
            colors = markdownColor(
                text = textColor,
                codeBackground = MaterialTheme.colorScheme.surfaceContainerHighest,
                inlineCodeBackground = MaterialTheme.colorScheme.surfaceContainerHighest
            ),
            typography = markdownTypography(
                text = readingStyle,
                paragraph = readingStyle,
                ordered = readingStyle,
                bullet = readingStyle,
                list = readingStyle,
                quote = quoteStyle,
                h1 = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                h2 = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                h3 = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                h4 = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                h5 = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                h6 = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                code = codeStyle,
                inlineCode = inlineCodeStyle
            ),
            imageTransformer = Coil3ImageTransformerImpl,
            annotator = mathAnnotator,
            inlineContent = mathInlineContent,
            components = components,
            modifier = modifier
        )
    }
}


/**
 * Collect inline GFM math nodes from the append-only parser snapshot.
 */
internal fun collectInlineMathNodes(
    snapshot: StreamingMarkdownState.Snapshot
): List<ASTNode> = buildList {
    fun visit(node: ASTNode) {
        if (node.type == GFMElementTypes.INLINE_MATH) add(node)
        node.children.forEach(::visit)
    }
    snapshot.stableAst.forEach(::visit)
    snapshot.unstableAstTail.forEach(::visit)
}

internal fun inlineMathContentId(node: ASTNode): String =
    "asitdo-inline-math-" + node.startOffset + "-" + node.endOffset

internal fun inlineMathPayload(source: String): String {
    val raw = source.trim()
    return if (raw.length >= 2 && raw.first() == '$' && raw.last() == '$') {
        raw.substring(1, raw.length - 1)
    } else {
        raw
    }
}

internal fun blockMathPayload(source: String): String {
    var raw = source.trim()
    if (raw.startsWith("$$")) raw = raw.removePrefix("$$")
    if (raw.endsWith("$$")) raw = raw.removeSuffix("$$")
    return raw.trim()
}

internal sealed interface MarkdownParagraphPart {
    data class Text(val node: ASTNode) : MarkdownParagraphPart
    data class BlockMath(val node: ASTNode) : MarkdownParagraphPart
}

/**
 * GFM block math is nested directly under a paragraph in JetBrains Markdown's AST.
 * Clone the non-math runs into paragraph nodes so MarkdownParagraph can keep handling
 * emphasis, links, inline code, and inline math without printing the display formula.
 */
internal fun splitParagraphAtBlockMath(
    paragraph: ASTNode,
    content: String
): List<MarkdownParagraphPart> = buildList {
    val textRun = mutableListOf<ASTNode>()

    fun flushTextRun() {
        if (textRun.isEmpty()) return
        val splitParagraph = CompositeASTNode(
            MarkdownElementTypes.PARAGRAPH,
            textRun.map { it.deepCopyForMarkdownRendering() }
        )
        if (splitParagraph.getTextInNode(content).toString().isNotBlank()) {
            add(MarkdownParagraphPart.Text(splitParagraph))
        }
        textRun.clear()
    }

    paragraph.children.forEach { child ->
        if (child.type == GFMElementTypes.BLOCK_MATH) {
            flushTextRun()
            add(MarkdownParagraphPart.BlockMath(child))
        } else {
            textRun += child
        }
    }
    flushTextRun()
}

private fun ASTNode.deepCopyForMarkdownRendering(): ASTNode {
    val copiedChildren = children.map { it.deepCopyForMarkdownRendering() }
    return if (copiedChildren.isEmpty()) {
        LeafASTNode(type, startOffset, endOffset)
    } else {
        CompositeASTNode(type, copiedChildren)
    }
}
