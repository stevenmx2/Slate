package com.slate.android
import org.junit.Assert.*
import org.junit.Test
class CodeEditorDocumentTest {
    @Test fun utf8BomAndCrLfRoundTrip(){
        val bytes=byteArrayOf(0xef.toByte(),0xbb.toByte(),0xbf.toByte())+"[settings]\r\nname=café\r\n".toByteArray()
        val doc=decodeEditorDocument(bytes)
        assertEquals("[settings]\r\nname=café\r\n",doc.text)
        assertArrayEquals(bytes,doc.encode(doc.text))
    }
    @Test fun utf16RoundTrip(){
        val bytes=byteArrayOf(0xff.toByte(),0xfe.toByte())+"hello\r\n".toByteArray(Charsets.UTF_16LE)
        val doc=decodeEditorDocument(bytes)
        assertArrayEquals(bytes,doc.encode(doc.text))
    }
    @Test(expected=IllegalArgumentException::class) fun rejectsBinary(){
        decodeEditorDocument(byteArrayOf(65,0,66))
    }
}
