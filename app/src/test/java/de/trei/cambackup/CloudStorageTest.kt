package de.trei.cambackup

import de.trei.cambackup.cloud.ChunkedUploadOutputStream
import de.trei.cambackup.cloud.CloudNetworkGate
import de.trei.cambackup.cloud.WebDavClient
import de.trei.cambackup.cloud.joinDisplayPath
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream

class CloudStorageTest {

    @Test
    fun webDavParsesPropfindListingAndSkipsSelf() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/remote.php/dav/files/tom/Backups/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/remote.php/dav/files/tom/Backups/Mein%20Handy/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/remote.php/dav/files/tom/Backups/IMG_0001.JPG</d:href>
                <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>4096</d:getcontentlength></d:prop></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()

        val items = WebDavClient.parsePropfind(
            xml = xml,
            baseEncodedPath = "/remote.php/dav/files/tom",
            queriedRelPath = "Backups",
            includeSelf = false,
        )
        assertEquals(2, items.size)
        val dir = items.first { it.isDirectory }
        val file = items.first { !it.isDirectory }
        assertEquals("Mein Handy", dir.name)
        assertEquals("Backups/Mein Handy", dir.displayPath)
        assertEquals("IMG_0001.JPG", file.name)
        assertEquals(4096L, file.sizeBytes)
        assertFalse(file.isDirectory)
    }

    @Test
    fun webDavParsesQuotaBytes() {
        val xml = """
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/</d:href>
                <d:propstat><d:prop>
                  <d:quota-available-bytes>1000000</d:quota-available-bytes>
                  <d:quota-used-bytes>250000</d:quota-used-bytes>
                </d:prop></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val quota = WebDavClient.parseQuota(xml)
        assertNotNull(quota)
        assertEquals(1_000_000L, quota!!.freeBytes)
        assertEquals(1_250_000L, quota.totalBytes)
    }

    @Test
    fun webDavRejectsHttpCleartextUrl() {
        try {
            WebDavClient.normalizeBaseUrl("http://example.com/dav")
            fail("Expected IllegalArgumentException for http:// URL")
        } catch (_: IllegalArgumentException) {
            // erwartet
        }
        assertEquals("https://cloud.example.com/dav", WebDavClient.normalizeBaseUrl("https://cloud.example.com/dav/").toString())
    }

    @Test
    fun webDavRejectsXxeDoctype() {
        val evilXml = """
            <?xml version="1.0"?>
            <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <d:multistatus xmlns:d="DAV:"><d:response><d:href>&xxe;</d:href></d:response></d:multistatus>
        """.trimIndent()
        try {
            WebDavClient.parsePropfind(evilXml, "", "", includeSelf = true)
            fail("Expected XML parser to reject DOCTYPE")
        } catch (_: Exception) {
            // erwartet
        }
    }

    @Test
    fun chunkedUploadSplitsIntoExactChunksAndHandlesEmptyFile() {
        val payload = ByteArray(10_500) { (it % 251).toByte() }
        val reassembled = ByteArrayOutputStream()
        val chunks = mutableListOf<Triple<Long, Int, Boolean>>()

        val out = ChunkedUploadOutputStream(chunkSize = 4096) { bytes, len, offset, isFinal ->
            chunks += Triple(offset, len, isFinal)
            reassembled.write(bytes, 0, len)
        }
        out.write(payload, 0, 1000)
        out.write(payload, 1000, payload.size - 1000)
        out.finish()

        assertArrayEquals(payload, reassembled.toByteArray())
        assertEquals(3, chunks.size)
        assertEquals(Triple(0L, 4096, false), chunks[0])
        assertEquals(Triple(4096L, 4096, false), chunks[1])
        assertEquals(Triple(8192L, 2308, true), chunks[2])

        // 0-Byte-Datei (z. B. Marker-Datei) muss genau einen leeren Final-Chunk senden
        var emptyFinalCalls = 0
        val emptyOut = ChunkedUploadOutputStream(chunkSize = 4096) { _, len, offset, isFinal ->
            assertEquals(0, len)
            assertEquals(0L, offset)
            assertTrue(isFinal)
            emptyFinalCalls++
        }
        emptyOut.finish()
        assertEquals(1, emptyFinalCalls)
    }

    @Test
    fun joinDisplayPathAvoidsDuplicateSlashes() {
        assertEquals("Backups/Pixel", joinDisplayPath("/Backups/", "/Pixel/"))
        assertEquals("Pixel", joinDisplayPath("", "Pixel"))
        assertEquals("Backups", joinDisplayPath("Backups", ""))
    }

    @Test
    fun cloudNetworkGateBlocksWhenDisabled() {
        CloudNetworkGate.setEnabled(false)
        assertFalse(CloudNetworkGate.isEnabled())
        try {
            CloudNetworkGate.requireEnabled()
            fail("Expected IOException when CloudNetworkGate is disabled")
        } catch (_: IOException) {
            // erwartet
        }
        CloudNetworkGate.setEnabled(true)
        assertTrue(CloudNetworkGate.isEnabled())
        CloudNetworkGate.requireEnabled()
        CloudNetworkGate.setEnabled(false)
    }
}
