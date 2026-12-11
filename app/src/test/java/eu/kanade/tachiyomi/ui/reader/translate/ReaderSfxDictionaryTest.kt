package eu.kanade.tachiyomi.ui.reader.translate

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReaderSfxDictionaryTest {

    @Test
    fun `matches exact and elongated Japanese SFX cleanly`() {
        ReaderSfxDictionary.lookup("ゴゴゴ", TranslateSourceLang.JAPANESE) shouldBe "RUMBLE"
        ReaderSfxDictionary.lookup("ゴゴゴゴッ！", TranslateSourceLang.JAPANESE) shouldBe "RUMBLE"
        ReaderSfxDictionary.lookup("ドン！", TranslateSourceLang.JAPANESE) shouldBe "BAM!"
        ReaderSfxDictionary.lookup("ドキドキ", TranslateSourceLang.JAPANESE) shouldBe "BA-DUMP"
        ReaderSfxDictionary.lookup("シーン", TranslateSourceLang.JAPANESE) shouldBe "SILENCE"
    }

    @Test
    fun `matches Korean manhwa SFX cleanly`() {
        ReaderSfxDictionary.lookup("두근두근", TranslateSourceLang.KOREAN) shouldBe "BA-DUMP"
        ReaderSfxDictionary.lookup("쾅!", TranslateSourceLang.KOREAN) shouldBe "CRASH!"
        ReaderSfxDictionary.lookup("스윽", TranslateSourceLang.KOREAN) shouldBe "SLIP"
    }

    @Test
    fun `returns null for regular spoken dialogue`() {
        ReaderSfxDictionary.lookup("お前は誰だ", TranslateSourceLang.JAPANESE).shouldBeNull()
        ReaderSfxDictionary.lookup("大丈夫か？", TranslateSourceLang.JAPANESE).shouldBeNull()
        ReaderSfxDictionary.lookup("어디 가세요", TranslateSourceLang.KOREAN).shouldBeNull()
    }
}
