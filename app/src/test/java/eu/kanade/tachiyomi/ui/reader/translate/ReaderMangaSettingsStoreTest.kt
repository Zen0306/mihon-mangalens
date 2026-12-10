package eu.kanade.tachiyomi.ui.reader.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReaderMangaSettingsStoreTest {

    @Test
    fun `keeps raw Japanese manga enabled while English manga stays off independently`() {
        val initial = "{}"
        val withJp = ReaderMangaSettingsStore.write(initial, 10L) {
            it.copy(enabled = true, sourceLangCode = "ja")
        }
        val withKr = ReaderMangaSettingsStore.write(withJp, 20L) {
            it.copy(enabled = true, sourceLangCode = "ko")
        }

        // English manga (id=30) has no override so it follows global default (false)
        ReaderMangaSettingsStore.resolveEnabled(true, false, withKr, 30L) shouldBe false
        ReaderMangaSettingsStore.resolveEnabled(true, false, withKr, 10L) shouldBe true
        ReaderMangaSettingsStore.resolveEnabled(true, false, withKr, 20L) shouldBe true

        ReaderMangaSettingsStore.resolveSourceLang(true, "ja", withKr, 10L) shouldBe TranslateSourceLang.JAPANESE
        ReaderMangaSettingsStore.resolveSourceLang(true, "ja", withKr, 20L) shouldBe TranslateSourceLang.KOREAN
        ReaderMangaSettingsStore.resolveSourceLang(true, "ja", withKr, 30L) shouldBe TranslateSourceLang.JAPANESE
    }

    @Test
    fun `falls back cleanly to global settings when per-manga mode is disabled`() {
        val raw = ReaderMangaSettingsStore.write("{}", 10L) {
            it.copy(enabled = true, sourceLangCode = "ko")
        }

        ReaderMangaSettingsStore.resolveEnabled(false, false, raw, 10L) shouldBe false
        ReaderMangaSettingsStore.resolveSourceLang(false, "ja", raw, 10L) shouldBe TranslateSourceLang.JAPANESE
    }
}
