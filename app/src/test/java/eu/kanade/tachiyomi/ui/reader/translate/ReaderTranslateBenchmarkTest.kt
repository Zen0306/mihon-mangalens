package eu.kanade.tachiyomi.ui.reader.translate

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReaderTranslateBenchmarkTest {

    @Test
    fun `panel orderer reads tall right manga column completely before stacked left column`() {
        // Classic 2-column Japanese manga page:
        // Right column has a tall panel spanning top-to-bottom (no full-page horizontal cut);
        // Left column has two stacked panels separated by a horizontal gutter.
        val bubbles = listOf(
            ReaderMergedBubble("L2", left = 100, top = 740, right = 380, bottom = 920, isVerticalOrigin = true),
            ReaderMergedBubble("L1", left = 100, top = 140, right = 380, bottom = 340, isVerticalOrigin = true),
            ReaderMergedBubble("R_MID", left = 620, top = 330, right = 880, bottom = 760, isVerticalOrigin = true),
            ReaderMergedBubble("R1", left = 620, top = 120, right = 880, bottom = 290, isVerticalOrigin = true),
            ReaderMergedBubble("R2", left = 620, top = 800, right = 880, bottom = 960, isVerticalOrigin = true),
        )

        val ordered = ReaderPanelOrderer.orderBubbles(
            bubbles = bubbles,
            imageWidth = 1000,
            imageHeight = 1400,
            rightToLeft = true,
            bitmap = null,
        )

        ordered.map { it.text } shouldContainExactly listOf("R1", "R_MID", "R2", "L1", "L2")
    }

    @Test
    fun `panel orderer splits double-page spread at spine reading right page before left page`() {
        val bubbles = listOf(
            ReaderMergedBubble("LEFT_TOP", left = 200, top = 100, right = 450, bottom = 260, isVerticalOrigin = true),
            ReaderMergedBubble(
                "RIGHT_BOT",
                left = 1350,
                top = 760,
                right = 1600,
                bottom = 920,
                isVerticalOrigin = true,
            ),
            ReaderMergedBubble(
                "RIGHT_TOP",
                left = 1350,
                top = 120,
                right = 1600,
                bottom = 280,
                isVerticalOrigin = true,
            ),
            ReaderMergedBubble("LEFT_BOT", left = 200, top = 740, right = 450, bottom = 900, isVerticalOrigin = true),
        )

        val ordered = ReaderPanelOrderer.orderBubbles(
            bubbles = bubbles,
            imageWidth = 1800,
            imageHeight = 1200,
            rightToLeft = true,
            bitmap = null,
        )

        ordered.map { it.text } shouldContainExactly listOf("RIGHT_TOP", "RIGHT_BOT", "LEFT_TOP", "LEFT_BOT")
    }

    @Test
    fun `panel orderer reads LTR webtoon panels top-to-bottom and left-to-right`() {
        val bubbles = listOf(
            ReaderMergedBubble("B2", left = 560, top = 620, right = 860, bottom = 780, isVerticalOrigin = false),
            ReaderMergedBubble("T2", left = 560, top = 120, right = 860, bottom = 280, isVerticalOrigin = false),
            ReaderMergedBubble("T1", left = 120, top = 120, right = 420, bottom = 280, isVerticalOrigin = false),
            ReaderMergedBubble("B1", left = 120, top = 620, right = 420, bottom = 780, isVerticalOrigin = false),
        )

        val ordered = ReaderPanelOrderer.orderBubbles(
            bubbles = bubbles,
            imageWidth = 1000,
            imageHeight = 1400,
            rightToLeft = false,
            bitmap = null,
        )

        ordered.map { it.text } shouldContainExactly listOf("T1", "T2", "B1", "B2")
    }

    @Test
    fun `language vote tracker ignores sparse English cover and locks Japanese across rich pages`() {
        val tracker = ReaderTranslationPolisher.LanguageVoteTracker()

        // Sparse cover / credits page should not lock AUTO
        tracker.recordPage(TranslateSourceLang.AUTO, glyphCount = 5) shouldBe null
        tracker.recordPage(TranslateSourceLang.JAPANESE, glyphCount = 4) shouldBe null

        // First moderately rich Japanese page records 1 vote (not yet locked)
        tracker.recordPage(TranslateSourceLang.JAPANESE, glyphCount = 16) shouldBe null
        tracker.bestSoFar() shouldBe TranslateSourceLang.JAPANESE

        // Second rich Japanese page locks JAPANESE
        tracker.recordPage(TranslateSourceLang.JAPANESE, glyphCount = 30) shouldBe TranslateSourceLang.JAPANESE
        tracker.lockedLanguage() shouldBe TranslateSourceLang.JAPANESE
    }

    @Test
    fun `garble detector flags screentone noise soup while accepting clean dialogue`() {
        ReaderTranslationPolisher.isLikelyGarbledOcr("##@%$*!?", TranslateSourceLang.JAPANESE) shouldBe true
        ReaderTranslationPolisher.isLikelyGarbledOcr("abc123///", TranslateSourceLang.JAPANESE) shouldBe true
        ReaderTranslationPolisher.isLikelyGarbledOcr("お前は誰だ！？", TranslateSourceLang.JAPANESE) shouldBe false
        ReaderTranslationPolisher.isLikelyGarbledOcr("괜찮아? 조심해!", TranslateSourceLang.KOREAN) shouldBe false
        ReaderTranslationPolisher.isLikelyGarbledOcr("没事吧？快跑！", TranslateSourceLang.CHINESE) shouldBe false
    }

    @Test
    fun `per-manga style profile overrides resolve tone, SFX mode, font, and all-caps independently`() {
        val json = ReaderMangaSettingsStore.write("{}", 77L) {
            it.copy(
                enabled = true,
                sourceLangCode = TranslateSourceLang.KOREAN.code,
                tonePresetId = TranslateTonePreset.WUXIA.id,
                sfxModeId = TranslateSfxMode.SKIP.id,
                fontStyleId = TranslateFontStyle.COMIC_NEUE.id,
                allCaps = false,
            )
        }

        ReaderMangaSettingsStore.resolveTonePreset(
            perMangaMode = true,
            globalToneId = TranslateTonePreset.NATURAL.id,
            rawJson = json,
            mangaId = 77L,
        ) shouldBe TranslateTonePreset.WUXIA

        ReaderMangaSettingsStore.resolveSfxMode(
            perMangaMode = true,
            globalSfxModeId = TranslateSfxMode.DICTIONARY.id,
            rawJson = json,
            mangaId = 77L,
        ) shouldBe TranslateSfxMode.SKIP

        ReaderMangaSettingsStore.resolveFontStyle(
            perMangaMode = true,
            globalFontId = TranslateFontStyle.BALSAMIQ.id,
            rawJson = json,
            mangaId = 77L,
        ) shouldBe TranslateFontStyle.COMIC_NEUE

        ReaderMangaSettingsStore.resolveAllCaps(
            perMangaMode = true,
            globalAllCaps = true,
            rawJson = json,
            mangaId = 77L,
        ) shouldBe false

        // When perMangaMode is false, falls back cleanly to globals
        ReaderMangaSettingsStore.resolveTonePreset(
            perMangaMode = false,
            globalToneId = TranslateTonePreset.SHONEN.id,
            rawJson = json,
            mangaId = 77L,
        ) shouldBe TranslateTonePreset.SHONEN
    }

    @Test
    fun `synthetic pipeline benchmark stays well under regression budget`() {
        val elements = (0 until 100).map { i ->
            val col = i % 4
            val row = i / 4
            val left = 60 + col * 240
            val top = 60 + row * 220
            ReaderOcrElement(
                text = "五条悟の領域展開その$i",
                left = left,
                top = top,
                right = left + 44,
                bottom = top + 110,
            )
        }

        val glossary = (0 until 50).joinToString("\n") { i ->
            "用語$i|別名$i=Term$i"
        } + "\n五条悟=Satoru Gojo\n領域展開=Domain Expansion"

        val sfxSamples = listOf("ゴゴゴ", "ドゴォ", "ドキッ", "パチッ", "バンッ", "ドンッ", "두근", "쿵")

        // Warmup
        val entries = ReaderGlossaryProcessor.parseEntries(glossary, "")
        val _ = ReaderBubbleMerger.merge(
            rawElements = elements.take(10),
            sourceLang = TranslateSourceLang.JAPANESE,
            imageWidth = 1080,
            imageHeight = 6000,
            filterFurigana = true,
            filterSfx = false,
            sfxMode = TranslateSfxMode.DICTIONARY,
        )

        val startNs = System.nanoTime()

        val merged = ReaderBubbleMerger.merge(
            rawElements = elements,
            sourceLang = TranslateSourceLang.JAPANESE,
            imageWidth = 1080,
            imageHeight = 6000,
            filterFurigana = true,
            filterSfx = false,
            sfxMode = TranslateSfxMode.DICTIONARY,
        )
        val ordered = ReaderPanelOrderer.orderBubbles(
            bubbles = merged,
            imageWidth = 1080,
            imageHeight = 6000,
            rightToLeft = true,
            bitmap = null,
        )
        val locked = ReaderGlossaryProcessor.lockTerms(ordered.map { it.text }, entries)
        val restored = ReaderGlossaryProcessor.restoreTerms(locked.texts, locked, entries)

        var sfxHits = 0
        repeat(200) { idx ->
            if (ReaderSfxDictionary.lookup(sfxSamples[idx % sfxSamples.size], TranslateSourceLang.AUTO) != null) {
                sfxHits++
            }
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        ordered.size shouldBeGreaterThan 10
        restored.size shouldBe ordered.size
        sfxHits shouldBe 200
        // Pure-Kotlin pipeline should run in a few milliseconds; 500ms guards against accidental O(N^3) regressions
        elapsedMs shouldBeLessThan 500L
    }
}
