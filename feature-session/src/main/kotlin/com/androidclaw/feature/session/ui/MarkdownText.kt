package com.androidclaw.feature.session.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private sealed interface MarkdownBlock {
    data class Paragraph(val text: String) : MarkdownBlock
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class ListItem(val marker: String, val text: String) : MarkdownBlock
    data class Quote(val text: String) : MarkdownBlock
    data class Code(val language: String?, val content: String) : MarkdownBlock
    data object Divider : MarkdownBlock
}

private fun parseMarkdown(source: String): List<MarkdownBlock> {
    val lines = source.replace("\r\n", "\n").split('\n')
    val blocks = ArrayList<MarkdownBlock>()
    val paragraph = StringBuilder()
    var index = 0

    fun flushParagraph() {
        if (paragraph.isNotEmpty()) {
            blocks += MarkdownBlock.Paragraph(paragraph.toString().trimEnd())
            paragraph.setLength(0)
        }
    }

    while (index < lines.size) {
        val line = lines[index]
        val trimmed = line.trimStart()
        when {
            trimmed.startsWith("```") -> {
                flushParagraph()
                val language = trimmed.removePrefix("```").trim().takeIf { it.isNotEmpty() }
                val code = StringBuilder()
                index++
                while (index < lines.size && !lines[index].trimStart().startsWith("```")) {
                    if (code.isNotEmpty()) code.append('\n')
                    code.append(lines[index])
                    index++
                }
                if (index < lines.size) index++
                blocks += MarkdownBlock.Code(language, code.toString())
            }

            trimmed.isEmpty() -> {
                flushParagraph()
                index++
            }

            Regex("^#{1,6}\\s+.*").matches(trimmed) -> {
                flushParagraph()
                val level = trimmed.takeWhile { it == '#' }.length
                blocks += MarkdownBlock.Heading(level, trimmed.drop(level).trim())
                index++
            }

            Regex("^([-*_])\\1{2,}$").matches(trimmed) -> {
                flushParagraph()
                blocks += MarkdownBlock.Divider
                index++
            }

            trimmed.startsWith("> ") || trimmed == ">" -> {
                flushParagraph()
                blocks += MarkdownBlock.Quote(trimmed.removePrefix(">").trimStart())
                index++
            }

            Regex("^[-*+]\\s+.*").matches(trimmed) -> {
                flushParagraph()
                blocks += MarkdownBlock.ListItem("•", trimmed.replaceFirst(Regex("^[-*+]\\s+"), ""))
                index++
            }

            Regex("^\\d+[.)]\\s+.*").matches(trimmed) -> {
                flushParagraph()
                val marker = Regex("^(\\d+)[.)]\\s+.*").find(trimmed)?.groupValues?.get(1) ?: "1"
                blocks += MarkdownBlock.ListItem(
                    "$marker.",
                    trimmed.replaceFirst(Regex("^\\d+[.)]\\s+"), ""),
                )
                index++
            }

            else -> {
                if (paragraph.isNotEmpty()) paragraph.append('\n')
                paragraph.append(line)
                index++
            }
        }
    }
    flushParagraph()
    return blocks
}

@Composable
fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = LocalContentColor.current,
) {
    val blocks = remember(text) { parseMarkdown(text) }
    val linkColor = MaterialTheme.colorScheme.primary
    val codeBackground = MaterialTheme.colorScheme.surfaceVariant
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MarkdownBlock.Paragraph -> {
                    Text(
                        text = inlineMarkdown(block.text, linkColor, codeBackground),
                        style = MaterialTheme.typography.bodyLarge,
                        color = color,
                        lineHeight = 22.sp,
                    )
                }

                is MarkdownBlock.Heading -> {
                    val style = when (block.level) {
                        1 -> MaterialTheme.typography.titleLarge
                        2 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.titleSmall
                    }
                    Text(
                        text = inlineMarkdown(block.text, linkColor, codeBackground),
                        style = style,
                        fontWeight = FontWeight.SemiBold,
                        color = color,
                    )
                }

                is MarkdownBlock.ListItem -> {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = block.marker,
                            style = MaterialTheme.typography.bodyLarge,
                            color = color,
                            modifier = Modifier.width(24.dp),
                        )
                        Text(
                            text = inlineMarkdown(block.text, linkColor, codeBackground),
                            style = MaterialTheme.typography.bodyLarge,
                            color = color,
                            lineHeight = 22.sp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                is MarkdownBlock.Quote -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .height(22.dp)
                                .background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(2.dp)),
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = inlineMarkdown(block.text, linkColor, codeBackground),
                            style = MaterialTheme.typography.bodyMedium,
                            fontStyle = FontStyle.Italic,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                is MarkdownBlock.Code -> {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            if (!block.language.isNullOrBlank()) {
                                Text(
                                    text = block.language,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                            }
                            Text(
                                text = block.content.ifEmpty { " " },
                                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                softWrap = false,
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                            )
                        }
                    }
                }

                MarkdownBlock.Divider -> HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

private fun inlineMarkdown(raw: String, linkColor: Color, codeBackground: Color): AnnotatedString =
    buildAnnotatedString {
        var index = 0
        while (index < raw.length) {
            when {
                raw.startsWith("**", index) -> {
                    val end = raw.indexOf("**", index + 2)
                    if (end > index + 2) {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append(raw.substring(index + 2, end))
                        }
                        index = end + 2
                    } else {
                        append(raw[index])
                        index++
                    }
                }

                raw[index] == '`' -> {
                    val end = raw.indexOf('`', index + 1)
                    if (end > index + 1) {
                        withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBackground)) {
                            append(raw.substring(index + 1, end))
                        }
                        index = end + 1
                    } else {
                        append(raw[index])
                        index++
                    }
                }

                raw[index] == '[' -> {
                    val match = Regex("^\\[([^\\]]+)]\\(([^)\\s]+)\\)").find(raw.substring(index))
                    val url = match?.groupValues?.get(2)
                    if (match != null && url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                        withLink(
                            LinkAnnotation.Url(
                                url = url,
                                styles = TextLinkStyles(
                                    style = SpanStyle(
                                        color = linkColor,
                                        textDecoration = TextDecoration.Underline,
                                    ),
                                ),
                            ),
                        ) {
                            append(match.groupValues[1])
                        }
                        index += match.value.length
                    } else {
                        append(raw[index])
                        index++
                    }
                }

                raw.startsWith("http://", index) || raw.startsWith("https://", index) -> {
                    val match = Regex("^https?://[^\\s)]+").find(raw.substring(index))
                    if (match != null) {
                        val rawUrl = match.value
                        val trailing = rawUrl.takeLastWhile { it == '.' || it == ',' || it == ';' || it == '。' || it == '，' }
                        val url = rawUrl.dropLast(trailing.length)
                        withLink(
                            LinkAnnotation.Url(
                                url = url,
                                styles = TextLinkStyles(
                                    style = SpanStyle(
                                        color = linkColor,
                                        textDecoration = TextDecoration.Underline,
                                    ),
                                ),
                            ),
                        ) {
                            append(url)
                        }
                        append(trailing)
                        index += match.value.length
                    } else {
                        append(raw[index])
                        index++
                    }
                }

                raw.startsWith("~~", index) -> {
                    val end = raw.indexOf("~~", index + 2)
                    if (end > index + 2) {
                        withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                            append(raw.substring(index + 2, end))
                        }
                        index = end + 2
                    } else {
                        append(raw[index])
                        index++
                    }
                }

                else -> {
                    append(raw[index])
                    index++
                }
            }
        }
    }
