package thysttv

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FixtureTest {
    @Test fun permitsOnlyBundledSegmentNames() {
        assertEquals(listOf("segment00.ts", "segment01.ts"), fixtureSegments(
            "#EXTM3U\n#EXTINF:2\nsegment00.ts\nsegment01.ts\nsegment00.ts\n#EXT-X-ENDLIST"
        ))
        for (invalid in listOf("../segment00.ts", "https://example.com/segment00.ts", "stream.ts", "")) {
            assertFailsWith<IllegalArgumentException> { fixtureSegments("#EXTM3U\n$invalid") }
        }
    }

    @Test fun extractsAndCleansUpFixture() {
        val root = Fixture.open().use { fixture ->
            val playlist = Path.of(URI(fixture.uri))
            fixtureSegments(Files.readString(playlist)).forEach {
                assertTrue(Files.size(playlist.parent.resolve(it)) > 0)
            }
            playlist.parent
        }
        assertFalse(Files.exists(root))
    }
}
