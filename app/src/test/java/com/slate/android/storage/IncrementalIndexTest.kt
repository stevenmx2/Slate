package com.slate.android.storage
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
class IncrementalIndexTest {
 @get:Rule val tmp=TemporaryFolder()
 @Test fun replacesOnlySelectedSubtree()=runBlocking {
    val root=tmp.newFolder("root")
    val a=File(root,"a").apply{mkdir()}
    val b=File(root,"b").apply{mkdir()}
    File(a,"one").writeBytes(ByteArray(10))
    File(b,"two").writeBytes(ByteArray(20))
    val scanner=StorageScanner()
    val before=scanner.scanIndexed(root)
    File(a,"one").writeBytes(ByteArray(40))
    File(b,"two").writeBytes(ByteArray(100))
    val merged=before.replaceSubtree(scanner.scanIndexed(a))!!
    assertEquals(60L,merged.root.bytes)
    assertEquals(40L,merged.snapshot(a)!!.bytes)
    assertEquals(20L,merged.snapshot(b)!!.bytes)
    assertEquals(40L,merged.root.largestFiles.first().bytes)
 }
 @Test fun removesFilesAndFoldersWithoutReadingUnrelatedStorage()=runBlocking {
    val root=tmp.newFolder("deleted")
    val a=File(root,"a").apply{mkdir()}
    val b=File(root,"b").apply{mkdir()}
    val one=File(a,"one").apply{writeBytes(ByteArray(10))}
    File(a,"keep").writeBytes(ByteArray(5))
    File(b,"two").writeBytes(ByteArray(20))
    val untouched=File(root,"untouched").apply{writeBytes(ByteArray(3))}
    val before=StorageScanner().scanIndexed(root)
    assertTrue(one.delete())
    assertTrue(b.deleteRecursively())
    untouched.writeBytes(ByteArray(99))
    val after=before.removeDeleted(setOf(one,b))!!
    assertEquals(8L,after.root.bytes)
    assertEquals(2L,after.root.files)
    assertEquals(5L,after.snapshot(a)!!.bytes)
    assertNull(after.snapshot(b))
    assertEquals(5L,after.root.largestFiles.first().bytes)
    assertEquals(2,after.root.largestFiles.size)
 }
 @Test fun refusesAnIndexWithoutDescendants()=runBlocking {
    val root=tmp.newFolder("incomplete")
    val folder=File(root,"folder").apply{mkdir()}
    val file=File(folder,"one").apply{writeBytes(ByteArray(10))}
    val before=StorageScanner().scanIndexed(root).copy(folders=emptyMap())
    assertNull(before.removeDeleted(setOf(file)))
 }
}
