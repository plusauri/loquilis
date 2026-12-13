package loquilis.core

import loquilis.model.BlobRef
import loquilis.model.Content

/** Text held in the record itself. */
public fun inlineContent(text: String, mediaType: String = ""): Content = Content(inline_ = text, media_type = mediaType)

/** Bytes held as a blob. [head] is the preview views and search snippets show without fetching them. */
public fun storedContent(blob: BlobRef, head: String, mediaType: String = blob.media_type): Content =
    Content(blob = blob, head = head, media_type = mediaType)

public val Content.isStored: Boolean get() = blob != null

/** What can be shown without touching the blob store: the whole text if inline, else its head. */
public val Content.preview: String get() = inline_ ?: head
