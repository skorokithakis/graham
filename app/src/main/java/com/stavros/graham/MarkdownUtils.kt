package com.stavros.graham

// The Markdown renderer has no support for GitHub's alert syntax, so it would print the marker of
// a callout such as `> [!QUESTION]` as literal text. The marker is removed so the alert reads as
// the plain quote the renderer does understand, and the rest of the line, including the title a
// callout may carry after its marker, is kept.
fun stripCalloutMarkers(text: String): String =
    text.replace(Regex("(?m)^([ \\t]*>[ \\t]*)\\[![A-Z]+\\][ \\t]*"), "$1")
