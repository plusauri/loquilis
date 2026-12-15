package loquilis.store

import com.squareup.wire.Instant
import loquilis.core.BlobSink
import loquilis.model.Branch
import loquilis.model.Content
import loquilis.model.Conversation
import loquilis.model.Entry
import loquilis.model.SearchHit
import loquilis.model.TurnSummary
import okio.ByteString

/** An entry's header, read from columns with no body decoded. [Entry.body] is null on [entry]. */
public data class EntryHead(val entry: Entry, val kind: String)

/**
 * A library of conversations on disk. Everything is paged, so nothing here holds a conversation in
 * memory. Reads may run while another thread writes, and writes go one at a time.
 */
public interface Store : BlobSink, AutoCloseable {
    /** Runs [block] as one atomic write. Nests: only the outermost call commits. */
    public fun <T> transaction(block: () -> T): T

    public fun putConversation(conversation: Conversation)
    public fun conversation(id: String): Conversation?
    public fun conversations(limit: Int, offset: Int = 0): List<Conversation>

    /**
     * Gives a conversation a new [title], touching nothing else, so a rename never undoes what a running agent
     * writes to the same row and the list keeps its order.
     */
    public fun renameConversation(id: String, title: String)

    /** Removes a conversation and all that was recorded for it, and any blob nothing else uses. It cannot be undone. */
    public fun deleteConversation(id: String)

    public fun putBranch(branch: Branch)
    public fun branches(conversationId: String): List<Branch>

    /** Stores one raw agent line verbatim, and returns its number in the conversation's raw log. */
    public fun appendRaw(conversationId: String, line: String): Long
    public fun rawCount(conversationId: String): Long
    public fun raw(conversationId: String, seqs: LongRange): List<String>

    /** Roughly how much [conversationId] holds ([ConversationSize]). */
    public fun size(conversationId: String): ConversationSize

    public fun appendEntry(entry: Entry)

    /** Replaces an entry already appended. Its id and seq do not change. */
    public fun updateEntry(entry: Entry)

    public fun entry(id: String): Entry?
    public fun entries(conversationId: String, seqs: LongRange): List<Entry>
    public fun heads(conversationId: String, seqs: LongRange): List<EntryHead>
    public fun lastSeq(conversationId: String): Long

    public fun turns(conversationId: String, branchId: String, offset: Int, limit: Int): List<TurnSummary>
    public fun turnCount(conversationId: String, branchId: String): Int

    /** The ordinal of the turn holding entry [seq], or 0 for an entry before the first turn. */
    public fun turnOf(conversationId: String, branchId: String, seq: Long): Int

    /** Recomputes the derived turn rows from entries. */
    public fun rebuildTurns(conversationId: String)

    public fun blob(sha256: String): ByteString?

    /**
     * Full-text search, best match first, across one conversation or the whole library. Each word
     * must match. A double-quoted part must match as a phrase. In [SearchHit.snippet], matches sit
     * between [MATCH_OPEN] and [MATCH_CLOSE].
     */
    public fun search(query: String, conversationId: String? = null, limit: Int = 50): List<SearchHit>

    public companion object {
        public const val MATCH_OPEN: Char = '\u0001'
        public const val MATCH_CLOSE: Char = '\u0002'
    }
}

/**
 * Roughly how much a conversation holds, in bytes as the library keeps them. [storedBytes] is its records and its
 * raw agent log, compressed where the store compresses; [userBytes] is the part of the records the person wrote,
 * which is close to the length of what they typed. Pictures and files are left out: one can be shared between
 * conversations.
 */
public data class ConversationSize(val storedBytes: Long, val userBytes: Long)

/** The whole text of [content], from wherever it lives. */
public fun Store.text(content: Content?): String =
    content?.inline_ ?: content?.blob?.let { blob(it.sha256)?.utf8() }.orEmpty()

/** Reads a range in pages, so walking a whole conversation never holds it all. */
public inline fun Store.forEachEntry(conversationId: String, pageSize: Long = 1000, action: (Entry) -> Unit) {
    val last = lastSeq(conversationId)
    var first = 1L
    while (first <= last) {
        entries(conversationId, first until first + pageSize).forEach(action)
        first += pageSize
    }
}
