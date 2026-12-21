package loquilis.views

/**
 * What a person sets for the whole console. The host keeps it between runs; the console only reads and changes it.
 *
 * [hiddenAgents] are left out of the new-conversation choice, though their conversations still open and go on.
 * [keepModelMinutes] is how long a local runner keeps a model in memory after it answers. The two side panels,
 * the conversation list and the inspector, keep whether they show and how wide they are (in dp).
 *
 * [editor] is the link that opens a file at a line, as a reply's `File.kt:42` asks (see [Editor]): one of
 * [Editor.known]'s templates, or any other. Blank opens files in their default app.
 */
public data class ConsoleSettings(
    val offlineOnly: Boolean = false,
    val hiddenAgents: Set<String> = emptySet(),
    val keepModelMinutes: Int = 2,
    val listShown: Boolean = true,
    val listWidth: Int = LIST_WIDTH,
    val inspectorShown: Boolean = true,
    val inspectorWidth: Int = INSPECTOR_WIDTH,
    val editor: String = Editor.standard.template,
) {
    public companion object {
        /** The choices offered for [keepModelMinutes]: freed at once is not one, since every reply would load it again. */
        public val KEEP_MINUTES: List<Int> = listOf(1, 2, 5)
        public const val LIST_WIDTH: Int = 260
        public const val INSPECTOR_WIDTH: Int = 420
    }
}
