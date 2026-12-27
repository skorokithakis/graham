package com.stavros.graham

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownPadding

/**
 * Renders Markdown in the one style that conversation bubbles and the Symphony reply share, over
 * whatever background the caller puts it on.
 *
 * [textColor] is the colour of that background's content, because the two callers differ: a
 * conversation bubble sits on `secondaryContainer` while the Symphony screen uses the screen's own
 * `surface`. Code and inline code keep that colour and are tinted with it instead, because a theme
 * colour such as `surfaceVariant` has no contrast against `secondaryContainer`; a translucent
 * layer of the caller's own colour works on any background.
 *
 * The default modifier fills the parent, as the renderer's own does: the conversation bubble relies
 * on it to keep its width, and a caller in a scrolling area passes its own instead.
 */
@Composable
fun MarkdownText(
    content: String,
    textColor: Color,
    modifier: Modifier = Modifier.fillMaxSize(),
) {
    // The renderer's defaults are display-sized headings and body-large prose; headings are pulled
    // down to the sizes a phone screen can hold, and prose keeps the body-large size the bubbles
    // already had, so the shared style does not grow them. Quotes keep their own smaller size.
    val body = MaterialTheme.typography.bodyLarge
    val quote = MaterialTheme.typography.bodyMedium.plus(SpanStyle(fontStyle = FontStyle.Italic))
    Markdown(
        content = content,
        modifier = modifier,
        colors = markdownColor(
            text = textColor,
            codeText = textColor,
            inlineCodeText = textColor,
            codeBackground = textColor.copy(alpha = 0.1f),
            inlineCodeBackground = textColor.copy(alpha = 0.1f),
            linkText = MaterialTheme.colorScheme.primary,
        ),
        typography = markdownTypography(
            h1 = MaterialTheme.typography.titleLarge,
            h2 = MaterialTheme.typography.titleMedium,
            h3 = MaterialTheme.typography.titleSmall,
            h4 = MaterialTheme.typography.titleSmall,
            h5 = MaterialTheme.typography.titleSmall,
            h6 = MaterialTheme.typography.titleSmall,
            text = body,
            paragraph = body,
            ordered = body,
            bullet = body,
            list = body,
            quote = quote,
            code = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            inlineCode = body.copy(fontFamily = FontFamily.Monospace),
        ),
        // The renderer's own spacing puts two dp between blocks, which reads as one wall of text
        // when a reply mixes paragraphs, lists and code.
        padding = markdownPadding(block = 6.dp),
    )
}
