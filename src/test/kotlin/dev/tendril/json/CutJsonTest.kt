package dev.tendril.json

import junit.framework.TestCase

class CutJsonTest : TestCase() {

    /** What [text] is closed off to, minified so the tests do not depend on spacing. */
    private fun closed(text: String, mark: Boolean = false) = CutJson.close(text, mark)?.let { it.json.toString() }

    fun `test whatever was cut, the open objects and arrays are closed`() {
        assertEquals("""{"a":[1,2]}""", closed("""{"a": [1, 2"""))
        assertEquals("""{"a":[1,2]}""", closed("""{"a": [1, 2, """))
        assertEquals("""{"a":[1]}""", closed("""{"a": [1, tr"""))
        assertEquals("""{"a":1}""", closed("""{"a": 1, """))
        assertEquals("""{"a":1,"b":null}""", closed("""{"a": 1, "b"""))
        assertEquals("""{"a":1,"b":null}""", closed("""{"a": 1, "b" :"""))
        assertEquals("""{"a":1,"b":null}""", closed("""{"a": 1, "b": nu"""))
        assertEquals("""{"a":12}""", closed("""{"a": 12"""))
        assertEquals("a number not done is dropped", """{"a":null}""", closed("""{"a": 1."""))
        assertEquals("""{}""", closed("""{"""))
        assertEquals("""[[],{}]""", closed("""[[], {"""))
    }

    fun `test a string cut is kept and closed, without a broken escape`() {
        assertEquals("""{"name":"Ada Lov"}""", closed("""{"name": "Ada Lov"""))
        assertEquals("a cut name gets null", """{"ke":null}""", closed("""{"ke"""))
        assertEquals("""{"q":"say \"hi"}""", closed("""{"q": "say \"hi"""))
        assertEquals("""{"q":"a"}""", closed("{\"q\": \"a\\"))
        assertEquals("""{"q":"a"}""", closed("""{"q": "a\u00"""))
        assertEquals("brackets in a string are text", """{"q":"[{"}""", closed("""{"q": "[{"""))
    }

    fun `test whole JSON, text that is not JSON and broken JSON are left alone`() {
        assertNull(closed("""{"a": 1}"""))
        assertNull(closed("""[1, 2]  """))
        assertNull(closed("plain text"))
        assertNull(closed("\"just a string"))
        assertNull(closed("""{"a": 1}}"""))
        assertNull(closed("""{"a" 1"""))
        assertNull(closed("""[1 2"""))
        assertNull(closed("""{"a": @"""))
        assertNull(closed("""{"a": [1}"""))
        assertNull(closed("   "))
    }

    fun `test with a mark, the innermost open part shows where it stopped`() {
        assertEquals("""{"a":[1,2,"… cut off here"]}""", closed("""{"a": [1, 2, """, mark = true))
        assertEquals("""{"a":["… cut off here"]}""", closed("""{"a": [""", mark = true))
        assertEquals("""{"a":1,"b":null,"…":"… cut off here"}""", closed("""{"a": 1, "b": nu""", mark = true))
        assertEquals("""{"…":"… cut off here"}""", closed("""{""", mark = true))
    }

    fun `test a recorded array cut at 64 KB still opens as a table, marked as not all of it`() {
        val rows = (1..2000).joinToString(", ", "[", "]") { """{"id": $it, "name": "customer number $it"}""" }
        val cut = rows.take(64 * 1024)
        val table = OpenJsonAsTable.tableOf(cut)!!
        assertTrue(table.truncated)
        assertEquals(listOf("id", "name"), table.columns)
        assertTrue(table.rows.size in 1000..2000)
        assertEquals("1", table.rows.first()[0])
        assertNotNull("a DTO is made of what is there", CreateDtoFromJson.parse(cut))
    }
}
