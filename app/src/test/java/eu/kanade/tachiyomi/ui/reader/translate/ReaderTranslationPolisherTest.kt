package eu.kanade.tachiyomi.ui.reader.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReaderTranslationPolisherTest {

    @Test
    fun `polishes awkward MT punctuation, spacing, and English capitalization`() {
        ReaderTranslationPolisher.polish(
            "what ? ! wait ... i can't believe it ! ! ! !",
            TranslateTargetLang.ENGLISH,
        ) shouldBe
            "What?! Wait… I can't believe it!!!"

        ReaderTranslationPolisher.polish("「 hello 」 ( really ? )", TranslateTargetLang.ENGLISH) shouldBe
            "\" hello \" (really?)"

        ReaderTranslationPolisher.polish(", : no way....", TranslateTargetLang.ENGLISH) shouldBe
            "No way…"
    }

    @Test
    fun `auto-detects Japanese, Korean, Chinese, and Latin scripts accurately`() {
        ReaderTranslationPolisher.detectScriptLanguage(listOf("お前は誰だ", "領域展開")) shouldBe
            TranslateSourceLang.JAPANESE

        ReaderTranslationPolisher.detectScriptLanguage(listOf("여기가 어디야?", "빨리 도망쳐!")) shouldBe
            TranslateSourceLang.KOREAN

        ReaderTranslationPolisher.detectScriptLanguage(listOf("你是谁", "快跑吧")) shouldBe
            TranslateSourceLang.CHINESE

        ReaderTranslationPolisher.detectScriptLanguage(listOf("Wait for me!", "Let's go")) shouldBe
            TranslateSourceLang.AUTO
    }
}
