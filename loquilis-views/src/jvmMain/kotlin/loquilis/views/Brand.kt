package loquilis.views

import androidx.compose.ui.graphics.painter.Painter

/** Who this console is. [about] is what hovering over the name shows, as label and value, one to a line. */
public class Brand(public val name: String, public val mark: Painter, public val about: List<Pair<String, String>> = emptyList())
