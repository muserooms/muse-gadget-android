package io.github.muserooms.muse.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class JsonNullTest {
    @Test fun anExplicitNullIsNoText() {
        val json = JSONObject("""{"none": null, "number": 1, "name": "Muse"}""")
        assertEquals("", json.text("none"))
        assertEquals("", json.text("missing"))
        assertEquals("", json.text("number"))
        assertEquals("device", json.text("none", "device"))
        assertEquals("Muse", json.text("name"))
    }

    /** On Android it turns an explicit null into "null". The org.json that unit tests run on does not, so no other test can tell. */
    @Test fun sourcesDoNotUseOptString() {
        val sources = listOf("core", "media-rtc", "wakeword").flatMap { File("../$it/src/main").walk() }.filter { it.extension == "kt" }
        assertTrue(sources.isNotEmpty())
        assertEquals(emptyList<String>(), sources.filter { "optString(" in it.readText() }.map { it.name })
    }
}
