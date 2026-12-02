package my.noveldokusha.core.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YamlHelpersTest {

    @Test
    fun `parses repository index with nested languages and urls containing colons and hashes`() {
        val yaml = """
            ---
            # Extension repository index
            version: "1.0.0"
            totalSources: 42
            languages:
              en:
                name: English
                count: 15
                url: https://raw.githubusercontent.com/org/repo/main/en/index.yaml # comment
              id:
                name: "Indonesian: Bahasa"
                url: https://example.com/path/#fragment
        """.trimIndent()

        val root = parseYamlMap(yaml)!!
        assertEquals("1.0.0", root["version"])
        assertEquals(42, root["totalSources"])

        @Suppress("UNCHECKED_CAST")
        val langs = root["languages"] as Map<String, Map<String, Any>>
        assertEquals("English", langs["en"]?.get("name"))
        assertEquals(15, langs["en"]?.get("count"))
        assertEquals(
            "https://raw.githubusercontent.com/org/repo/main/en/index.yaml",
            langs["en"]?.get("url")
        )
        assertEquals("Indonesian: Bahasa", langs["id"]?.get("name"))
        assertEquals("https://example.com/path/#fragment", langs["id"]?.get("url"))
    }

    @Test
    fun `parses sources list with both same-indent and indented sequences`() {
        val yaml = """
            language: en
            sources:
            - id: site_a
              name: Site A
              version: "1.2.3"
              content_type: novel
              url: https://example.com/a.lua
              icon: https://example.com/a.png
              description: |
                First line
                Second line
            - id: site_b
              name: 'Site B #2'
              version: 2.0.0
              url: https://example.com/b.lua
              icon: https://example.com/b.png
              enabled: true
        """.trimIndent()

        val root = parseYamlMap(yaml)!!
        assertEquals("en", root["language"])

        @Suppress("UNCHECKED_CAST")
        val sources = root["sources"] as List<Map<String, Any>>
        assertEquals(2, sources.size)
        assertEquals("site_a", sources[0]["id"])
        assertEquals("First line\nSecond line\n", sources[0]["description"])
        assertEquals("site_b", sources[1]["id"])
        assertEquals("Site B #2", sources[1]["name"])
        assertEquals("2.0.0", sources[1]["version"])
        assertEquals(true, sources[1]["enabled"])
    }

    @Test
    fun `parses flow maps, flow lists, and quoted escapes`() {
        val yaml = """
            sourceType: local
            tags: [fantasy, "action, adventure", 'slice''s']
            nested: {codeUrl: "https://a.test/plugin.lua", retries: 3}
        """.trimIndent()

        val root = parseYamlMap(yaml)!!
        assertEquals("local", root["sourceType"])
        assertEquals(listOf("fantasy", "action, adventure", "slice's"), root["tags"])

        @Suppress("UNCHECKED_CAST")
        val nested = root["nested"] as Map<String, Any>
        assertEquals("https://a.test/plugin.lua", nested["codeUrl"])
        assertEquals(3, nested["retries"])
    }

    @Test
    fun `blank or non-map root returns null`() {
        assertNull(parseYamlMap("   \n# just comment"))
        assertNull(parseYamlMap("- item1\n- item2"))
    }

    @Test
    fun `empty list or scalar null leaves valid map`() {
        val yaml = """
            sources: []
            description: ~
            active: false
        """.trimIndent()
        val root = parseYamlMap(yaml)!!
        assertTrue((root["sources"] as List<*>).isEmpty())
        assertNull(root["description"])
        assertEquals(false, root["active"])
    }
}
