package tv.own.owntv.features.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArabicSearchNormalizerTest {

    @Test
    fun `normalizes alef variants, diacritics, tatweel, taa marbuta, and digits`() {
        assertEquals("احمد محمد", ArabicSearchNormalizer.normalize("أَحْمَدُ مُحَمَّد"))
        assertEquals("الحياه علي 2026", ArabicSearchNormalizer.normalize("الحَـياة على ٢٠٢٦"))
        assertEquals("امير الاسلام", ArabicSearchNormalizer.normalize("أمير الإسلام"))
        assertEquals("مسوول رييسي", ArabicSearchNormalizer.normalize("مسؤول رئيسي"))
    }

    @Test
    fun `matches normalized arabic queries regardless of spelling variant`() {
        assertTrue(ArabicSearchNormalizer.matches("الأخبار العاجلة ٢٠٢٦", "الاخبار العاجله 2026"))
        assertTrue(ArabicSearchNormalizer.matches("مُسَلْسَلُ العائلة", "مسلسل العايله"))
    }
}
