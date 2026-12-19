package loquilis.views

import androidx.compose.ui.graphics.painter.Painter

/**
 * Who this console is. [about] is what hovering over the name shows first, as label and value, one to a line: what the
 * host knows of itself, such as its version and license. The console adds what it finds on this computer below it.
 * [notice], when there is one, heads the New conversation page.
 */
public class Brand(
    public val name: String,
    public val mark: Painter,
    public val about: List<Pair<String, String>> = emptyList(),
    public val notice: BrandNotice? = null,
)

/**
 * A line from the host at the top of the New conversation page, such as what a license adds, with a button when
 * [action] is given.
 */
public class BrandNotice(public val text: String, public val action: String? = null, public val onAction: () -> Unit = {})

/** This library's own version, from its jar; null when it runs from source. */
internal val loquilisVersion: String? = Brand::class.java.`package`?.implementationVersion
