package eu.kanade.tachiyomi.ui.reader.translate

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReaderGlossaryProcessorTest {

    @Test
    fun `merges global and per-manga glossaries with series priority and longest-first order`() {
        val entries = ReaderGlossaryProcessor.parseEntries(
            globalGlossary = "先輩=Senpai, 五条=Gojo",
            mangaGlossary = "五条悟=Satoru Gojo\n五条=Mr. Gojo",
        )

        entries shouldHaveSize 3
        entries[0].source shouldBe "五条悟"
        entries[0].target shouldBe "Satoru Gojo"
        entries.first { it.source == "五条" }.target shouldBe "Mr. Gojo"
    }

    @Test
    fun `locks glossary terms with sentinel tokens and restores tolerating case and spaces`() {
        val entries = ReaderGlossaryProcessor.parseEntries(
            globalGlossary = "",
            mangaGlossary = "五条悟=Satoru Gojo, 領域展開=Domain Expansion",
        )
        val locked = ReaderGlossaryProcessor.lockTerms(
            listOf("五条悟の領域展開だ！"),
            entries,
        )

        locked.texts.single().contains("五条悟") shouldBe false
        locked.texts.single().contains("領域展開") shouldBe false

        val gojoId = locked.tokens.entries.first { it.value == "Satoru Gojo" }.key
        val domainId = locked.tokens.entries.first { it.value == "Domain Expansion" }.key

        // Simulate Free Online lowercasing and adding spaces around sentinel tokens
        val simulatedMtOutput = listOf("It's zxq $gojoId k's Zxq${domainId}k !")
        val restored = ReaderGlossaryProcessor.restoreTerms(simulatedMtOutput, locked, entries)

        restored shouldBe listOf("It's Satoru Gojo's Domain Expansion!")
    }

    @Test
    fun `persists and removes per-manga glossaries cleanly in JSON`() {
        val afterFirst = ReaderGlossaryProcessor.writeMangaGlossary("{}", 101L, "ルフィ=Luffy")
        val afterSecond = ReaderGlossaryProcessor.writeMangaGlossary(afterFirst, 202L, "炭治郎=Tanjiro")

        ReaderGlossaryProcessor.readMangaGlossary(afterSecond, 101L) shouldBe "ルフィ=Luffy"
        ReaderGlossaryProcessor.readMangaGlossary(afterSecond, 202L) shouldBe "炭治郎=Tanjiro"
        ReaderGlossaryProcessor.readMangaGlossary(afterSecond, 999L) shouldBe ""

        val afterClear = ReaderGlossaryProcessor.writeMangaGlossary(afterSecond, 101L, "   ")
        ReaderGlossaryProcessor.readMangaGlossary(afterClear, 101L) shouldBe ""
        ReaderGlossaryProcessor.readMangaGlossary(afterClear, 202L) shouldBe "炭治郎=Tanjiro"
    }

    @Test
    fun `applies Japanese honorific defaults at lowest priority when enabled`() {
        val entries = ReaderGlossaryProcessor.parseEntries(
            globalGlossary = "",
            mangaGlossary = "先輩=Senior",
            includeHonorificDefaults = true,
        )

        entries.first { it.source == "先輩" }.target shouldBe "Senior"
        entries.first { it.source == "お兄ちゃん" }.target shouldBe "Onii-chan"
    }

    @Test
    fun `expands pipe-separated aliases cleanly`() {
        val entries = ReaderGlossaryProcessor.parseEntries(
            globalGlossary = "",
            mangaGlossary = "五条悟|五条先生|悟=Gojo",
        )

        entries shouldHaveSize 3
        entries.first { it.source == "五条悟" }.target shouldBe "Gojo"
        entries.first { it.source == "五条先生" }.target shouldBe "Gojo"
        entries.first { it.source == "悟" }.target shouldBe "Gojo"
    }

    @Test
    fun `exports and imports glossary backup JSON cleanly`() {
        val mangaJson = ReaderGlossaryProcessor.writeMangaGlossary("{}", 42L, "五条悟|五条先生=Gojo")
        val exported = ReaderGlossaryProcessor.exportBackupJson("先輩=Senpai", mangaJson)
        val imported = ReaderGlossaryProcessor.importBackupJson(exported)

        imported?.globalGlossary shouldBe "先輩=Senpai"
        imported?.mangaGlossaries?.get("42") shouldBe "五条悟|五条先生=Gojo"
    }
}
