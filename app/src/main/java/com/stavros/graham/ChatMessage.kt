package com.stavros.graham

data class ChatMessage(
    val id: Int,
    val text: String,
    val isUser: Boolean,
    val isItalic: Boolean = false,
    val audioFilePath: String? = null,
    // True while the reply's recording is still receiving its stream, which its bubble shows in
    // place of the replay button. Only set for replies that were actually spoken.
    val isAudioPending: Boolean = false,
)
