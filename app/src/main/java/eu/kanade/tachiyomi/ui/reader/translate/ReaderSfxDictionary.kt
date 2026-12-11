package eu.kanade.tachiyomi.ui.reader.translate

/**
 * Curated Japanese & Korean manga/manhwa SFX dictionary so iconic sound effects translate
 * cleanly into natural comic lettering instead of literal MT gibberish.
 */
object ReaderSfxDictionary {

    private val STRIP_TRAILING = Regex("[ー〜～ッっ!！?？・。\\.\\s]+$")
    private val COLLAPSE_REPEATED = Regex("([\\u30A0-\\u30FF\\u3040-\\u309F\\uAC00-\\uD7AF])\\1{2,}")

    private val JP_SFX = mapOf(
        "ゴゴ" to "MENACING",
        "ゴゴゴ" to "RUMBLE",
        "ドド" to "BOOM",
        "ドドド" to "RUMBLE!",
        "ドン" to "BAM!",
        "ドーン" to "BOOM!",
        "ドカン" to "KABOOM!",
        "ドゴ" to "CRASH!",
        "ドゴォ" to "SMASH!",
        "ドガ" to "WHAM!",
        "ドサ" to "THUD",
        "ドスン" to "THUMP!",
        "ドクン" to "BA-DUMP",
        "ドキ" to "THUMP",
        "ドキドキ" to "BA-DUMP",
        "バキ" to "CRACK!",
        "バキン" to "SNAP!",
        "バン" to "BANG!",
        "バーン" to "BAM!",
        "バタン" to "SLAM!",
        "バサ" to "FLAP",
        "パチ" to "SNAP",
        "パチン" to "CLICK",
        "パッ" to "FLASH!",
        "パン" to "SMACK!",
        "ピタ" to "STOP",
        "ピカ" to "FLASH",
        "ピキ" to "CRACK",
        "ビク" to "FLINCH!",
        "ビキ" to "SNAP",
        "ビリ" to "ZAP!",
        "ビリビリ" to "CRACKLE",
        "ガタ" to "RATTLE",
        "ガタン" to "CLATTER",
        "ガチャン" to "CLANK!",
        "ガシ" to "GRAB!",
        "ガブ" to "CHOMP!",
        "ガーン" to "SHOCK!",
        "カッ" to "FLASH!",
        "カチ" to "CLICK",
        "カラン" to "CLINK",
        "キラン" to "GLINT",
        "キラ" to "SPARKLE",
        "ギュ" to "SQUEEZE",
        "ギュッ" to "GRIP",
        "ギロ" to "GLARE",
        "ギシ" to "CREAK",
        "ギィ" to "CREAK",
        "ザッ" to "DASH!",
        "ザワ" to "MURMUR",
        "ザワザワ" to "MURMUR",
        "ザー" to "POUR",
        "サッ" to "SWISH",
        "サラ" to "RUSTLE",
        "シュ" to "WHOOSH",
        "シュッ" to "SWISH!",
        "シュン" to "WHIR",
        "シーン" to "SILENCE",
        "シクシク" to "SNIFFLE",
        "ジッ" to "STARE",
        "ジロ" to "STARE",
        "ジワ" to "OOZE",
        "ズキュン" to "THROB!",
        "ズキン" to "THROB",
        "ズドン" to "BOOM!",
        "ズバ" to "SLASH!",
        "ズバッ" to "SLASH!",
        "ズズ" to "DRAG",
        "スッ" to "SLIP",
        "スヤ" to "SNOOZE",
        "タタ" to "DASH",
        "ダッ" to "DASH!",
        "ダン" to "SLAM!",
        "チラ" to "GLANCE",
        "チッ" to "TSK",
        "チュ" to "SMOOCH",
        "ニコ" to "SMILE",
        "ニヤ" to "SMIRK",
        "ニタ" to "GRIN",
        "ハッ" to "GASP!",
        "ハァ" to "PANT",
        "ヒュ" to "WHOOSH",
        "ヒュン" to "ZIP!",
        "フッ" to "HEH",
        "フワ" to "FLOAT",
        "ブル" to "SHIVER",
        "ブルブル" to "TREMBLE",
        "ボッ" to "FWOOSH!",
        "ボコ" to "POW!",
        "ポタ" to "DRIP",
        "ポン" to "PAT",
        "モグ" to "MUNCH",
        "ムカ" to "GRR",
        "メラ" to "BLAZE",
        "ワナワナ" to "SHAKE",
        "ワイワイ" to "CHATTER",
    )

    private val KR_SFX = mapOf(
        "두근" to "BA-DUMP",
        "두근두근" to "BA-DUMP",
        "쾅" to "CRASH!",
        "쿵" to "THUD!",
        "퍼억" to "WHAM!",
        "퍽" to "POW!",
        "짝" to "SLAP!",
        "철컥" to "CLICK",
        "끼익" to "CREAK",
        "휘익" to "WHOOSH",
        "슈욱" to "SWISH!",
        "번쩍" to "FLASH!",
        "파직" to "ZAP!",
        "우르릉" to "RUMBLE",
        "덜덜" to "SHIVER",
        "움찔" to "FLINCH!",
        "꿀꺽" to "GULP",
        "피식" to "SMIRK",
        "쓱" to "SLIP",
        "스윽" to "SLIP",
        "탁" to "TAP",
        "털썩" to "THUMP",
        "와장창" to "SHATTER!",
        "부스럭" to "RUSTLE",
    )

    fun lookup(raw: String, sourceLang: TranslateSourceLang): String? {
        val cleaned = raw.trim().replace(" ", "")
        if (cleaned.isEmpty() || cleaned.length > 10) return null

        val table = when (sourceLang) {
            TranslateSourceLang.KOREAN -> KR_SFX
            TranslateSourceLang.JAPANESE -> JP_SFX
            else -> JP_SFX + KR_SFX
        }

        table[cleaned]?.let { return it }

        val stripped = STRIP_TRAILING.replace(cleaned, "")
        if (stripped.isNotEmpty()) {
            table[stripped]?.let { return it }
            val collapsed3 = COLLAPSE_REPEATED.replace(stripped) { m -> m.groupValues[1].repeat(3) }
            table[collapsed3]?.let { return it }
            val collapsed2 = COLLAPSE_REPEATED.replace(stripped) { m -> m.groupValues[1].repeat(2) }
            table[collapsed2]?.let { return it }
        }
        return null
    }
}
