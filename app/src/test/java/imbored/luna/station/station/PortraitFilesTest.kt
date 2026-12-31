package imbored.luna.station.station

import org.junit.Assert.assertEquals
import org.junit.Test

class PortraitFilesTest {
    @Test fun `a type with a charset is split`() {
        assertEquals("text/html" to "utf-8", PortraitFiles.splitType("text/html; charset=utf-8"))
        assertEquals("text/javascript" to "UTF-8", PortraitFiles.splitType("text/javascript;Charset=\"UTF-8\""))
    }

    @Test fun `a type without one has none`() {
        assertEquals("model/gltf-binary" to null, PortraitFiles.splitType("model/gltf-binary"))
        assertEquals("text/plain" to null, PortraitFiles.splitType("text/plain; format=flowed"))
    }

    @Test fun `no type at all is just bytes`() {
        assertEquals("application/octet-stream" to null, PortraitFiles.splitType(null))
        assertEquals("application/octet-stream" to null, PortraitFiles.splitType(""))
    }
}
