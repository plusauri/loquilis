package loquilis.views

import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.KeyShortcut
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.MenuBar

/** One line of the console's menu bar: the action it asks for, and its words. A [toggle] line shows a check mark. */
public data class ConsoleMenuItem(val action: ConsoleAction, val label: String, val toggle: Boolean = false)

/** One menu: its title, the letter that opens it from the keyboard on Windows and Linux, and its lines. */
public data class ConsoleMenu(val title: String, val mnemonic: Char, val items: List<ConsoleMenuItem>)

/** The console's menu bar. Every line is a [ConsoleAction], the same thing its key and its button ask for. */
public val ConsoleMenus: List<ConsoleMenu> = listOf(
    ConsoleMenu(
        "File", 'F',
        listOf(
            ConsoleMenuItem(ConsoleAction.NewConversation, "New conversation"),
            ConsoleMenuItem(ConsoleAction.RenameConversation, "Rename…"),
            ConsoleMenuItem(ConsoleAction.CopyConversationAsMarkdown, "Copy as Markdown"),
            ConsoleMenuItem(ConsoleAction.ExportConversation, "Export…"),
            ConsoleMenuItem(ConsoleAction.DeleteConversation, "Delete…"),
        ),
    ),
    ConsoleMenu(
        "View", 'V',
        listOf(
            ConsoleMenuItem(ConsoleAction.ToggleConversationList, "Conversation list", toggle = true),
            ConsoleMenuItem(ConsoleAction.ToggleInspector, "Inspector", toggle = true),
        ),
    ),
)

/** Whether [action] has something to act on: the lines about a conversation need one showing. */
public fun LibraryState.canPerform(action: ConsoleAction): Boolean = when (action) {
    ConsoleAction.RenameConversation,
    ConsoleAction.DeleteConversation,
    ConsoleAction.CopyConversationAsMarkdown,
    ConsoleAction.ExportConversation,
    -> currentId != null
    ConsoleAction.NewConversation, ConsoleAction.ToggleConversationList, ConsoleAction.ToggleInspector -> true
}

/** Whether a [toggle][ConsoleMenuItem.toggle] line shows its check mark. */
public fun LibraryState.isOn(action: ConsoleAction): Boolean = when (action) {
    ConsoleAction.ToggleConversationList -> listPanel.shown
    ConsoleAction.ToggleInspector -> inspectorPanel.shown
    else -> false
}

/** [this] as the menu shows it: the command key is Command on a Mac ([mac]) and Control elsewhere. */
public fun KeyChord.shortcut(mac: Boolean): KeyShortcut = KeyShortcut(
    key = key,
    ctrl = if (mac) control else command,
    meta = mac && command,
    alt = option,
    shift = shift,
)

/**
 * The console's menu bar, File and View, built from [ConsoleMenus]. A line shows the key [keys] gives its action.
 * On a Mac it takes the place of the host app's menus while the console has focus, as any window's does.
 */
@Composable
public fun FrameWindowScope.ConsoleMenuBar(state: LibraryState, keys: KeyBindings = DefaultKeys, mac: Boolean = onMac) {
    val keyFor = keys.entries.associate { (chord, action) -> action to chord.shortcut(mac) }
    MenuBar {
        ConsoleMenus.forEach { menu ->
            Menu(menu.title, mnemonic = menu.mnemonic) {
                menu.items.forEach { item ->
                    val ask = { state.perform(item.action, AskedBy.Menu) }
                    if (item.toggle) {
                        CheckboxItem(item.label, checked = state.isOn(item.action), shortcut = keyFor[item.action]) { ask() }
                    } else {
                        Item(item.label, shortcut = keyFor[item.action], enabled = state.canPerform(item.action), onClick = ask)
                    }
                }
            }
        }
    }
}
