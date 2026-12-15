package loquilis.views

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import loquilis.model.Conversation
import loquilis.store.ConversationSize
import loquilis.store.modelInUse
import plusauri.ui.CopyableTooltipBody

/** One conversation's facts, label and value, in the order its hover card shows them. */
internal fun conversationFacts(
    conversation: Conversation,
    turns: Int,
    size: ConversationSize,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): List<Pair<String, String>> = listOfNotNull(
    "Agent" to listOf(agentLabel(conversation.agent?.cli.orEmpty()), conversation.modelInUse.orEmpty())
        .filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "Not recorded" },
    "Folder" to conversation.workspace_path.ifEmpty { "None: this agent needs no folder" },
    conversation.created_at?.let {
        "Created" to DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withLocale(locale).format(it.atZone(zone))
    },
    "Turns" to "$turns",
    "Stored" to "about ${bytes(size.storedBytes)}",
    "You wrote" to "about ${bytes(size.userBytes)}, roughly ${wordsIn(size.userBytes)}",
)

/** Words from bytes of English, at about six bytes a word with its space. */
internal fun wordsIn(bytes: Long): String = plural(((bytes + 3) / 6).toInt(), "word", "words")

/**
 * The hover card on a conversation's line: who, where, when and how much, as a table. Read when the card opens, so
 * the turns and sizes are current. Copied whole with the button, label and value per line.
 */
@Composable
internal fun ConversationFactsCard(state: LibraryState, conversation: Conversation) {
    val facts = remember(conversation) {
        val turns = conversation.main_branch_id.takeIf { it.isNotEmpty() }?.let { state.store.turnCount(conversation.id, it) } ?: 0
        conversationFacts(conversation, turns, state.store.size(conversation.id))
    }
    // The kit's copyable card body: the same title row, with the copy button pinned top-right, as every other hover card.
    CopyableTooltipBody(
        title = conversation.shownTitle,
        copyText = { (listOf(conversation.shownTitle) + facts.map { (label, value) -> "$label: $value" }).joinToString("\n") },
    ) {
        val ink = LocalContentColor.current
        for ((label, value) in facts) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(label, color = ink.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(76.dp))
                Text(value, color = ink.copy(alpha = 0.92f), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
