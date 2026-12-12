package com.arslan.textgrab

import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OcrEngineTest {
    private fun read(asset: String): String = runBlocking {
        val bitmap = InstrumentationRegistry.getInstrumentation().context.assets.open(asset).use(BitmapFactory::decodeStream)
        val reading = OcrEngine.read(bitmap)
        (OcrEngine.refine(bitmap, reading) ?: reading.result).fullText
    }

    private fun assertReads(asset: String, vararg expected: String) {
        val text = read(asset)
        expected.forEach { assertTrue("\"$it\" missing in: $text", it in text) }
    }

    @Test
    fun outlinedCyrillic() = assertReads("cyrillic.png", "думайте")

    @Test
    fun mixedScripts() = assertReads("mixed.png", "Привет", "сегодня", "Hello world", "Bakışı", "مرحبا بكم", "العربية")

    @Test
    fun cyrillicAndLatinInOneLine() = assertReads(
        "cyrillic_latin.png",
        "Android 15+ со стандартным AOSP-",
        "LSPosed (API 93+ с поддержкой",
        "Включённый штатный Circle to Search",
        "Работает на AOSP и",
        "Telegram app and tap Настройки",
        "Hello world, this is plain English text",
        "Bakışı değişen öğrenci şöyle düşündü",
    )

    @Test
    fun isolatedArabicLetters() = assertReads("arabic.png", "ك", "ن", "ق", "خ")
}
