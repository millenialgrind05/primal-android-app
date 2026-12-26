package net.primal.android.notes.translation

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.Test

class NoteTextProtectorTest {

    @Test
    fun protectsUrlsMentionsHashtagsAndNostrEntities() {
        val source = "gm https://primal.net/home " +
            "nostr:npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq8q8q #nostr @alice"
        val protected = NoteTextProtector.protect(source)

        protected.text shouldNotContain "https://primal.net/home"
        protected.text shouldNotContain "#nostr"
        protected.tokens.size shouldBe 4

        val restored = NoteTextProtector.restore(protected.text, protected.tokens)
        restored shouldBe source
    }

    @Test
    fun restoresPlaceholdersEvenWhenSpacesAreInserted() {
        val protected = NoteTextProtector.protect("see https://example.com please")
        val mangled = protected.text.replace("[[T0]]", "[ [ T0 ] ]")
        NoteTextProtector.restore(mangled, protected.tokens) shouldContain "https://example.com"
    }

    @Test
    fun notesWithOnlyLinksAreNotOfferedForTranslation() {
        NoteTextProtector.hasTranslatableText("https://example.com #nostr") shouldBe false
        NoteTextProtector.hasTranslatableText("hola https://example.com") shouldBe true
    }
}
