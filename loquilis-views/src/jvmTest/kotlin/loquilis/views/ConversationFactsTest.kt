package loquilis.views

import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import loquilis.model.AgentBinding
import loquilis.model.Conversation
import loquilis.store.ConversationSize
import loquilis.store.SqliteStore

class ConversationFactsTest {
    @Test
    fun theCardNamesAgentFolderCreatedTurnsAndSize() {
        val conversation = Conversation(
            id = "c",
            title = "Taxes",
            created_at = Instant.parse("2026-12-14T15:30:00Z"),
            agent = AgentBinding(cli = "claude", model = "claude-opus-5-5"),
            workspace_path = "/Users/someone/Cogilis",
        )
        val facts = conversationFacts(conversation, turns = 7, size = ConversationSize(48_200, 1_200), zone = ZoneOffset.UTC, locale = Locale.US).toMap()
        assertEquals("Claude · claude-opus-5-5", facts["Agent"])
        assertEquals("/Users/someone/Cogilis", facts["Folder"])
        assertTrue(facts.getValue("Created").startsWith("Dec 14, 2026"), facts["Created"])
        assertEquals("7", facts["Turns"])
        assertEquals("about 47.1 KB", facts["Stored"])
        assertEquals("about 1.2 KB, roughly 200 words", facts["You wrote"])
    }

    @Test
    fun anAgentWithNoFolderSaysSo() {
        val facts = conversationFacts(Conversation(id = "c", agent = AgentBinding(cli = "local")), 0, ConversationSize(0, 0)).toMap()
        assertEquals("None: this agent needs no folder", facts["Folder"])
        assertEquals("about 0 B, roughly 0 words", facts["You wrote"])
    }

    @Test
    fun theSizeCountsRecordsAndTheRawLogAndWhatThePersonWrote() {
        val size = Fixture.store.size(Fixture.conversationId)
        assertTrue(size.storedBytes > 0)
        assertTrue(size.userBytes in 1 until size.storedBytes, "$size")
        SqliteStore.open(tempDir().resolve("size.sqlite")).use { store ->
            val small = store.size(store.writeConversation("Small", turns = 1))
            val large = store.size(store.writeConversation("Large", turns = 50))
            assertTrue(large.storedBytes > small.storedBytes, "$small $large")
            assertEquals(ConversationSize(0, 0), store.size("none"))
        }
    }
}
