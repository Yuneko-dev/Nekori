package tachiyomi.presentation.core.components

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class StepperValueTest {

    @Test
    fun `integer reading controls show their actual units`() {
        assertEquals("16px", formatStepperValue(16, unit = "px"))
        assertEquals("10px", formatStepperValue(10, unit = "px"))
        assertEquals("40px", formatStepperValue(40, unit = "px"))
        assertEquals("0dp", formatStepperValue(0, unit = "dp"))
        assertEquals("16dp", formatStepperValue(16, unit = "dp"))
        assertEquals("50dp", formatStepperValue(50, unit = "dp"))
        assertEquals("300dp", formatStepperValue(300, unit = "dp"))
    }

    @Test
    fun `Float reading controls show decimals rather than ticks`() {
        assertEquals("1.6x", formatStepperValue(16, 10, "x"))
        assertEquals("0.1x", formatStepperValue(1, 10, "x"))
        assertEquals("5.0x", formatStepperValue(50, 10, "x"))
        assertEquals("0.0em", formatStepperValue(0, 10, "em"))
        assertEquals("0.5em", formatStepperValue(5, 10, "em"))
        assertEquals("10.0em", formatStepperValue(100, 10, "em"))
    }

    @Test
    fun `stepper formatting and parsing accept only current whole and tenths scales`() {
        assertThrows(IllegalArgumentException::class.java) { formatStepperValue(16, 2) }
        assertThrows(IllegalArgumentException::class.java) { parseStepperValue("8", 2) }
    }

    @Test
    fun `decimal input accepts dot and comma and rounds to the nearest tenth`() {
        assertEquals(16, parseStepperValue("1.6", 10, 1..50))
        assertEquals(16, parseStepperValue("1,6", 10, 1..50))
        assertEquals(16, parseStepperValue("1.59", 10, 1..50))
        assertEquals(16, parseStepperValue("1.55", 10, 1..50))
        assertEquals(5, parseStepperValue("0,5", 10, 0..30))
        assertEquals(0, parseStepperValue("0", 10, 0..100))
    }

    @Test
    fun `format and parse round trip every selected reading range`() {
        for (range in listOf(10..40, 0..100, 0..300)) {
            for (value in range) {
                assertEquals(value, parseStepperValue(formatStepperValue(value), valueRange = range))
            }
        }
        for (range in listOf(1..50, 0..100, 0..30)) {
            for (value in range) {
                assertEquals(value, parseStepperValue(formatStepperValue(value, 10), 10, range))
            }
        }
    }

    @Test
    fun `out of range input is rejected before rounding instead of clamped`() {
        assertNull(parseStepperValue("9", valueRange = 10..40))
        assertNull(parseStepperValue("41", valueRange = 10..40))
        assertNull(parseStepperValue("101", valueRange = 0..100))
        assertNull(parseStepperValue("301", valueRange = 0..300))
        assertNull(parseStepperValue("0.09", 10, 1..50))
        assertNull(parseStepperValue("5.01", 10, 1..50))
        assertNull(parseStepperValue("6.0", 10, 1..50))
        assertNull(parseStepperValue("10.01", 10, 0..100))
        assertNull(parseStepperValue("3.01", 10, 0..30))
        assertNull(parseStepperValue("-0.01", 10, 0..30))
    }

    @Test
    fun `invalid nonfinite and overflowing input cannot become a valid value`() {
        val invalid = listOf(
            "", "-", ".", ",", "text", "1x", "1.2.3", "NaN", "Infinity", "-Infinity", "1e9999",
            "9".repeat(400),
        )
        invalid.forEach { input ->
            assertNull(parseStepperValue(input, 10, 1..50), input)
        }
        assertNull(parseStepperValue("2147483648"))
        assertNull(parseStepperValue("-2147483649"))
        assertNull(parseStepperValue("214748364.8", 10))
        assertNull(parseStepperValue("1e308", 10))
    }

    @Test
    fun `integer input does not silently remove decimals or garbage`() {
        assertEquals(16, parseStepperValue("16", valueRange = 10..40))
        assertNull(parseStepperValue("16.5", valueRange = 0..300))
        assertNull(parseStepperValue("16,5", valueRange = 0..300))
        assertNull(parseStepperValue("1a6", valueRange = 10..40))
    }

    @Test
    fun `base and Vietnamese title and error format the same endpoints with units`() {
        val endpoints = listOf(
            Triple(10..40, 1, "px"),
            Triple(1..50, 10, "x"),
            Triple(0..100, 10, "em"),
            Triple(0..30, 10, "em"),
            Triple(0..100, 1, "dp"),
            Triple(0..300, 1, "dp"),
        ).map { (range, scale, unit) ->
            formatStepperValue(range.first, scale, unit) to formatStepperValue(range.last, scale, unit)
        }
        for (locale in listOf("base", "vi")) {
            val strings = stepperStrings(locale)
            val language = Locale.forLanguageTag(if (locale == "base") "en" else "vi")
            for ((min, max) in endpoints) {
                assertEquals(
                    if (locale == "base") "Enter value ($min–$max)" else "Nhập giá trị ($min–$max)",
                    String.format(language, strings.getValue("stepper_enter_value"), min, max),
                )
                assertEquals(
                    if (locale == "base") {
                        "Must be between $min and $max"
                    } else {
                        "Giá trị phải nằm trong khoảng $min đến $max"
                    },
                    String.format(language, strings.getValue("stepper_value_range_error"), min, max),
                )
            }
        }
    }

    // Check the authored resource templates without claiming Android/Moko or Compose UI acceptance.
    private fun stepperStrings(locale: String): Map<String, String> {
        val relativePath = "i18n-novel/src/commonMain/moko-resources/$locale/strings.xml"
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, relativePath) }
            .firstOrNull { it.isFile }
            ?: error("Cannot find $relativePath from the test working directory")
        val strings = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(file).getElementsByTagName("string")
        return (0 until strings.length)
            .map { strings.item(it) as Element }
            .filter { it.getAttribute("name").startsWith("stepper_") }
            .associate { it.getAttribute("name") to it.textContent }
    }
}
