package io.github.shoalapps.common.player.cast

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CastPartsTest {
    @Test fun propertyListsComeBackTheSame() {
        val list = mapOf("a" to 1L, "big" to 70_000L, "part" to 1.5, "yes" to true, "words" to "naïve", "long" to "x".repeat(300), "more" to listOf(1L, mapOf("deep" to false)))
        assertEquals(list, Plist.readMap(Plist.write(list)))
        assertArrayEquals(byteArrayOf(1, 2), Plist.readMap(Plist.write(mapOf("b" to byteArrayOf(1, 2))))["b"] as ByteArray)
        assertEquals((0..300L).toList(), Plist.readMap(Plist.write(mapOf("l" to (0..300L).toList())))["l"])
    }

    @Test fun nonsenseIsNoPropertyList() {
        assertTrue(Plist.readMap(ByteArray(0)).isEmpty())
        assertTrue(Plist.readMap("bplist00".toByteArray() + ByteArray(60) { -1 }).isEmpty())
        assertTrue(Plist.readMap("<plist><dict><key>a</key>".toByteArray()).isEmpty())
    }

    @Test fun xmlPropertyLists() {
        val xml = "<?xml version=\"1.0\"?><plist version=\"1.0\">\n<dict>\n <key>duration</key> <real>12.5</real><key>ready</key><true/><key>none</key><array/>" +
            "<key>ranges</key><array><dict><key>start</key><integer>3</integer></dict></array><key>who</key><string>a &amp; b</string></dict></plist>"
        assertEquals(mapOf("duration" to 12.5, "ready" to true, "none" to emptyList<Any>(), "ranges" to listOf(mapOf("start" to 3L)), "who" to "a & b"), Plist.readMap(xml.toByteArray()))
    }

    @Test fun longPairingValuesAreSplit() {
        val key = ByteArray(384) { it.toByte() }
        val bytes = Tlv.write(Tlv.STEP to byteArrayOf(3), Tlv.KEY to key)
        assertEquals(3 + 384 + 4, bytes.size)
        assertArrayEquals(key, Tlv.read(bytes)[Tlv.KEY])
    }

    @Test fun castMessages() {
        val message = CastMessage("sender-0", "receiver-0", "urn:x", "{\"a\":\"${"é".repeat(200)}\"}")
        assertEquals(message, CastMessage.read(message.bytes()))
    }

    @Test fun everythingInAPlaylistGoesThroughThePhone() {
        val seen = mutableListOf<String>()
        val out = Relay.rewrite(
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"../key.bin\"\n#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"5@0\"\n#EXTINF:2,\nseg 1.ts?a=b\n\n/root.ts\nhttps://other.example/x.ts\nfile:///etc/hosts\n",
            "https://a.example/b/c/list.m3u8?t=1",
        ) { seen += it; "R${seen.size}" }
        assertEquals("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"R1\"\n#EXT-X-MAP:URI=\"R2\",BYTERANGE=\"5@0\"\n#EXTINF:2,\nR3\n\nR4\nR5\nfile:///etc/hosts\n", out)
        assertEquals(listOf("https://a.example/b/key.bin", "https://a.example/b/c/init.mp4", "https://a.example/b/c/seg 1.ts?a=b", "https://a.example/root.ts", "https://other.example/x.ts"), seen)
    }

    @Test fun whatATvSaysAboutItself() {
        assertTrue(AirPlayFeatures(mapOf("features" to "0x5A7FFFF7,0x1E")).run { playsVideo && !second && !wantsCode })
        assertTrue(!AirPlayFeatures(emptyMap()).playsVideo)
    }
}
