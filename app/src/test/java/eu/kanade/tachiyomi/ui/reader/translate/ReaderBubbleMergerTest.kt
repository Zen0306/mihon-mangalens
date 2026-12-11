package eu.kanade.tachiyomi.ui.reader.translate

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReaderBubbleMergerTest {

    @Test
    fun `cleans misread kana prolonged vowel marks, vertical ellipsis, border bars, and stray CJK spaces`() {
        ReaderBubbleMerger.cleanText("ス|パI", TranslateSourceLang.JAPANESE) shouldBe "スーパー"
        ReaderBubbleMerger.cleanText("え|っ︙", TranslateSourceLang.JAPANESE) shouldBe "えーっ…"
        ReaderBubbleMerger.cleanText("|お前 は 誰だ｜", TranslateSourceLang.JAPANESE) shouldBe "お前は誰だ"
    }

    @Test
    fun `orders vertical Japanese columns right-to-left and top-to-bottom`() {
        val elements = listOf(
            ReaderOcrElement("誰だ", left = 400, top = 110, right = 436, bottom = 220),
            ReaderOcrElement("お前は", left = 450, top = 100, right = 486, bottom = 230),
        )

        val merged = ReaderBubbleMerger.merge(
            rawElements = elements,
            sourceLang = TranslateSourceLang.JAPANESE,
            imageWidth = 1000,
            imageHeight = 1500,
            filterFurigana = true,
            filterSfx = true,
        )

        merged shouldHaveSize 1
        merged.first().text shouldBe "お前は誰だ"
    }

    @Test
    fun `strips narrow right-side furigana while preserving left-side dialogue`() {
        val elements = listOf(
            ReaderOcrElement("漢字", left = 300, top = 100, right = 344, bottom = 240),
            ReaderOcrElement("かんじ", left = 346, top = 108, right = 362, bottom = 228),
            ReaderOcrElement("だ", left = 260, top = 104, right = 290, bottom = 190),
        )

        val merged = ReaderBubbleMerger.merge(
            rawElements = elements,
            sourceLang = TranslateSourceLang.JAPANESE,
            imageWidth = 1000,
            imageHeight = 1500,
            filterFurigana = true,
            filterSfx = true,
        )

        merged shouldHaveSize 1
        merged.first().text shouldBe "漢字だ"
    }

    @Test
    fun `keeps double-page spread bubbles separated across spine and ordered right page first`() {
        val elements = listOf(
            ReaderOcrElement("左のセリフ", left = 840, top = 200, right = 880, bottom = 360),
            ReaderOcrElement("右のセリフ", left = 920, top = 200, right = 960, bottom = 360),
        )

        val merged = ReaderBubbleMerger.merge(
            rawElements = elements,
            sourceLang = TranslateSourceLang.JAPANESE,
            imageWidth = 1800,
            imageHeight = 1200,
            filterFurigana = true,
            filterSfx = true,
        )

        merged shouldHaveSize 2
        merged[0].text shouldBe "右のセリフ"
        merged[1].text shouldBe "左のセリフ"
    }

    @Test
    fun `filters oversized katakana SFX when enabled`() {
        val elements = listOf(
            ReaderOcrElement("ドゴォ", left = 100, top = 100, right = 180, bottom = 340),
            ReaderOcrElement("逃げるぞ", left = 600, top = 200, right = 636, bottom = 330),
        )

        val merged = ReaderBubbleMerger.merge(
            rawElements = elements,
            sourceLang = TranslateSourceLang.JAPANESE,
            imageWidth = 1000,
            imageHeight = 1500,
            filterFurigana = true,
            filterSfx = true,
        )

        merged shouldHaveSize 1
        merged.first().text shouldBe "逃げるぞ"
    }

    @Test
    fun `drops isolated single-character artwork hallucinations while keeping real bubbles`() {
        val elements = listOf(
            ReaderOcrElement("一", left = 120, top = 120, right = 148, bottom = 140),
            ReaderOcrElement("0", left = 220, top = 400, right = 240, bottom = 425),
            ReaderOcrElement("大丈夫か", left = 600, top = 200, right = 638, bottom = 330),
        )

        val merged = ReaderBubbleMerger.merge(
            rawElements = elements,
            sourceLang = TranslateSourceLang.JAPANESE,
            imageWidth = 1000,
            imageHeight = 1500,
            filterFurigana = true,
            filterSfx = true,
        )

        merged shouldHaveSize 1
        merged.first().text shouldBe "大丈夫か"
    }

    @Test
    fun `keeps curated SFX tagged as isSfx in DICTIONARY mode while dropping unknown oversized katakana`() {
        val elements = listOf(
            ReaderOcrElement("ゴゴゴ", left = 100, top = 100, right = 180, bottom = 320),
            ReaderOcrElement("ゾビャ", left = 100, top = 700, right = 180, bottom = 920),
            ReaderOcrElement("逃げるぞ", left = 600, top = 200, right = 636, bottom = 330),
        )

        val merged = ReaderBubbleMerger.merge(
            rawElements = elements,
            sourceLang = TranslateSourceLang.JAPANESE,
            imageWidth = 1000,
            imageHeight = 1500,
            filterFurigana = true,
            filterSfx = false,
            sfxMode = TranslateSfxMode.DICTIONARY,
        )

        merged shouldHaveSize 2
        merged.first { it.text == "ゴゴゴ" }.isSfx shouldBe true
        merged.first { it.text == "逃げるぞ" }.isSfx shouldBe false
    }
}
