// SPDX-License-Identifier: GPL-3.0-only
package com.slate.android.storage

import androidx.lifecycle.AndroidViewModel
import com.slate.android.StorageHistory
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.app.Application
import android.os.Environment
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ScanState(val directory: File? = null, val snapshot: Snapshot? = null, val running: Boolean = false, val visited: Long = 0, val error: String? = null, val scanId: Long = 0, val currentPath: String = "", val measuredBytes: Long = 0L, val elapsedMs: Long = 0L, val fresh: Boolean = false, val largestLoading: Boolean = false, val saved: Boolean = false, val partialRefresh:Boolean = false)

class StorageModel(app:Application) : AndroidViewModel(app) {
    private val primary=Environment.getExternalStorageDirectory()
    private val store=IndexStore(File(app.filesDir,"storage-index.gz"),primary)
    private var savedIndex:IndexedScan?=null
    private var diskChecked=false
    internal val exclusions=ExclusionStore(app)
    internal val history=StorageHistory(app)
    private val persistence=Mutex()
    private var saveJob:Job?=null
    private var backgroundJob:Job?=null
    private var checkedSession=false
    private var lastCompleteIndexAt=0L
    private var lastCompleteIndexEpoch=-1L
    private val scanner = StorageScanner()
    private var privilegedIndex=false
    private suspend fun scanWithAccess(directory:File,excluded:Set<File>,previous:IndexedScan?,onProgress:(ScanProgress)->Unit={}):IndexedScan{
        if(shizukuGranted()&&directory.toPath().startsWith(primary.toPath())){
            try{return withProtectedRead(getApplication<Application>()){scanner.scanIndexed(directory,excluded,previous,protectedReader=it,onProgress=onProgress)}}
            catch(e:CancellationException){throw e}catch(_:Exception){}
        }
        return scanner.scanIndexed(directory,excluded,previous,onProgress=onProgress)
    }
    private val mutable = MutableStateFlow(ScanState())
    val state = mutable.asStateFlow()
    private var job: Job? = null
    private var generation = 0L
    private val cache = LinkedHashMap<File, Snapshot>()
    private val indexes=LinkedHashMap<File,IndexedScan>()
    private var largestJob: Job? = null
    private val partialRoots=HashSet<File>()

    private val catalogMutex=Mutex()
    private var catalogEpoch=0L
    private val dirtyCatalogFolders=linkedSetOf<File>()
    private var fullCatalogRefresh=false
    private var catalogVersion=-1L
    private var catalogTime=0L
    private var catalogRoots=emptyList<String>()
    private var browserCatalog:com.slate.android.FileCatalog?=null
    private val browserStore=com.slate.android.BrowserCatalogStore(app.cacheDir)
    private var catalogDiskChecked=false
    internal suspend fun restoreFileCatalog(volumes:List<Volume>):com.slate.android.FileCatalog?=catalogMutex.withLock{
        cachedFileCatalog(volumes)?.let{return@withLock it}
        if(catalogDiskChecked)return@withLock null
        val (saved,ageMs)=withContext(Dispatchers.IO){
            val age=(System.currentTimeMillis()-browserStore.lastModified()).coerceAtLeast(0L)
            browserStore.read(volumes) to age
        }
        // Leaving the manager can cancel the read; only mark completed attempts.
        catalogDiskChecked=true
        if(saved==null)return@withLock null
        browserCatalog=saved;catalogRoots=volumes.map{it.root.path}.sorted()
        if(ageMs<300000L&&catalogEpoch==0L){
            catalogTime=android.os.SystemClock.elapsedRealtime()-ageMs
            catalogVersion=catalogEpoch
        }
        saved
    }
    internal fun invalidateFileCatalog(folder:File?=null){catalogEpoch++;if(folder==null||dirtyCatalogFolders.size>=128){fullCatalogRefresh=true;dirtyCatalogFolders.clear()}else if(!fullCatalogRefresh){dirtyCatalogFolders.add(folder)}}
    internal fun cachedFileCatalog(volumes:List<Volume>):com.slate.android.FileCatalog? =
        browserCatalog.takeIf{catalogRoots==volumes.map{it.root.path}.sorted()}
    internal suspend fun fileCatalog(volumes:List<Volume>):com.slate.android.FileCatalog = catalogMutex.withLock {
        val roots=volumes.map{it.root.path}.sorted()
        val now=android.os.SystemClock.elapsedRealtime()
        cachedFileCatalog(volumes)?.takeIf{catalogVersion==catalogEpoch&&now-catalogTime<300000}?.let{return@withLock it}
        val epoch=catalogEpoch
        // A complete in-memory index can supply personal files without another disk walk.
        // Cleanup exclusions and partial indexes must not hide files in the manager.
        val current=indexes[primary]?.takeIf{catalogEpoch==0L && !privilegedIndex && primary !in partialRoots && exclusions.absolute().isEmpty()}
        val dirty=if(fullCatalogRefresh)emptyList() else dirtyCatalogFolders.toList()
        val old=cachedFileCatalog(volumes)
        val result=withContext(Dispatchers.IO){
            if(old!=null&&!old.incomplete&&dirty.isNotEmpty()&&dirty.all{folder->!protectedAppPath(folder.toPath())&&volumes.any{folder.toPath().startsWith(it.root.toPath())}}){
                val replacements=dirty.map{folder->val volume=volumes.first{folder.toPath().startsWith(it.root.toPath())};val sub=com.slate.android.buildFileCatalog(listOf(Volume(folder,volume.label)),null);sub.copy(files=sub.files.map{it.copy(root=volume.root)})}
                if(replacements.any{it.incomplete})com.slate.android.buildFileCatalog(volumes,current)else com.slate.android.FileCatalog(old.files.filterNot{row->dirty.any{row.entry.file.toPath().startsWith(it.toPath())}}+replacements.flatMap{it.files}.distinctBy{it.entry.file.path},false)
            }else com.slate.android.buildFileCatalog(volumes,current)
        }
        if(epoch==catalogEpoch){dirtyCatalogFolders.clear();fullCatalogRefresh=false}
        browserCatalog=result;catalogRoots=roots;catalogTime=android.os.SystemClock.elapsedRealtime();catalogVersion=epoch
        if(!result.incomplete)withContext(Dispatchers.IO){browserStore.write(volumes,result)}
        result
    }

    // Only reuse a recent, complete nonprivileged snapshot. Unknown external changes
    // are reconciled by the next normal scan; destructive actions still revalidate paths.
    internal fun cleanupIndex(root:File):IndexedScan?{
        if(privilegedIndex||root!=primary||exclusions.absolute().isNotEmpty()||lastCompleteIndexEpoch!=catalogEpoch||android.os.SystemClock.elapsedRealtime()-lastCompleteIndexAt>30000)return null
        val index=indexes[root]?:return null
        if(index.root.rootUnreadable||root in partialRoots)return null
        return index
    }
    internal suspend fun personalCategories():List<CategoryStats>? {
        val indexed=indexes[primary] ?: savedIndex ?: return null
        return withContext(Dispatchers.Default){indexed.personalCategories()}
    }

    internal fun syncProtectedAccess():Boolean{
        val allowed=shizukuGranted()
        if(allowed==privilegedIndex)return false
        invalidate();privilegedIndex=allowed;checkedSession=false
        return true
    }
    fun open(directory: File, refresh: Boolean = false) {
        syncProtectedAccess()
        if(!refresh && mutable.value.directory==directory && mutable.value.running) return
        job?.cancel()
        largestJob?.cancel()
        val id = ++generation
        val previous=if(refresh && directory==primary) indexes[primary] ?: savedIndex else null
        val parentIndex=if(refresh && directory!=primary) indexes.values.toList().asReversed().firstOrNull{it.folders.containsKey(directory)} else null
        if (refresh) { clearIndexes() }
        cache[directory]?.let { mutable.value = ScanState(directory,it,scanId=id,partialRefresh=partialRoots.any{root->directory.toPath().startsWith(root.toPath())}); return }
        val saved=savedIndex
        val indexed=indexes.values.toList().asReversed().firstOrNull{directory==it.root.directory || it.folders.containsKey(directory)} ?: saved?.takeIf{directory==it.root.directory || it.folders.containsKey(directory)}
        if(indexed!=null) {
            val original=if(directory==indexed.root.directory) indexed.root else indexed.folders.getValue(directory)
            val needsLargest=directory!=indexed.root.directory && original.files>0
            mutable.value=ScanState(directory,original,scanId=id,largestLoading=needsLargest,saved=indexed===saved,partialRefresh=indexed.root.directory in partialRoots)
            if(needsLargest) largestJob=viewModelScope.launch {
                val complete=withContext(Dispatchers.Default){indexed.snapshot(directory)}
                if(generation==id && complete!=null) {
                    if(indexed!==saved) {cache[directory]=complete;if(cache.size>16)cache.remove(cache.keys.first())}
                    mutable.value=ScanState(directory,complete,scanId=id,saved=indexed===saved,partialRefresh=indexed.root.directory in partialRoots)
                }
            }
            if(indexed===saved)checkSession()
            return
        }
        backgroundJob?.cancel()
        mutable.value = ScanState(directory = directory, running = true, scanId = id)
        job = viewModelScope.launch {
            try {
                if(!diskChecked && directory.toPath().startsWith(primary.toPath())) {
                    val loaded=withContext(Dispatchers.IO){store.load()}
                    if(generation!=id)return@launch
                    diskChecked=true
                    savedIndex=loaded
                    if(loaded!=null && (directory==primary || loaded.folders.containsKey(directory))) {mutable.value=ScanState(directory=directory);open(directory);return@launch}
                }
                val result = withContext(Dispatchers.IO) {
                    scanWithAccess(directory,exclusions.absolute(),previous) { progress ->
                        mutable.update { previous ->
                            if (previous.scanId == id && previous.running) previous.copy(visited = progress.visited, currentPath = progress.path, measuredBytes = progress.bytes, elapsedMs = progress.elapsedMs) else previous
                        }
                    }
                }
                val merged=if(parentIndex!=null)withContext(Dispatchers.Default){parentIndex.replaceSubtree(result)}else null
                if (generation == id) {
                    if(merged!=null){indexes[merged.root.directory]=merged;partialRoots.add(merged.root.directory)}
                    if (!result.root.rootUnreadable) {
                        indexes[directory]=result
                        if(indexes.size>2)indexes.remove(indexes.keys.first())
                        cache[directory] = result.root
                        if (cache.size > 16) cache.remove(cache.keys.first())
                    }
                    mutable.value = ScanState(directory, result.root, scanId = id, fresh=true)
                    if(directory==primary && !result.root.rootUnreadable) {
                        savedIndex=null
                        checkedSession=true
                        lastCompleteIndexAt=android.os.SystemClock.elapsedRealtime();lastCompleteIndexEpoch=catalogEpoch
                        history.record(result.root,id)
                        if(!privilegedIndex)persist(result)

                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (generation == id) mutable.value = ScanState(directory, error = e.message ?: "Scan failed", scanId = id)
            }
        }
    }

    // A successful local deletion is a known mutation of the measured index.
    // Recompute aggregates and largest files in memory, not by rescanning storage.
    internal suspend fun reconcileDeletion(directory:File,targets:List<Entry>,allSucceeded:Boolean){
        val deleted=targets.map{it.file}.toSet()
        deleted.mapNotNull{it.parentFile}.distinct().forEach{invalidateFileCatalog(it)}
        backgroundJob?.cancel()
        val id=generation
        val prior=indexes.toMap()
        val oldSaved=savedIndex
        val refreshed=if(allSucceeded)withContext(Dispatchers.Default){
            val next=LinkedHashMap<File,IndexedScan>()
            for((base,index) in prior){
                if(deleted.any{base.toPath().startsWith(it.toPath())})continue
                val changed=index.removeDeleted(deleted)
                if(changed!=null)next[base]=changed
            }
            val current=next.values.toList().asReversed().firstOrNull{directory==it.root.directory || it.folders.containsKey(directory)}
            val snapshot=current?.snapshot(directory)
            if(snapshot==null)null else next to snapshot
        }else null
        if(generation!=id || mutable.value.directory!=directory)return
        if(refreshed==null){
            // A partial failure may have removed some descendants. Verify on disk.
            open(directory,refresh=true)
            return
        }
        largestJob?.cancel()
        val (next,snapshot)=refreshed
        indexes.clear();indexes.putAll(next)
        cache.clear();cache[directory]=snapshot
        partialRoots.retainAll(next.keys)
        val primaryIndex=next[primary]
        if(primaryIndex!=null && primary !in partialRoots){
            savedIndex=null
            lastCompleteIndexAt=android.os.SystemClock.elapsedRealtime()
            lastCompleteIndexEpoch=catalogEpoch
            history.record(primaryIndex.root,System.nanoTime())
            if(!privilegedIndex)persist(primaryIndex)
        }else if(deleted.any{it.toPath().startsWith(primary.toPath())}){
            // Never restore an old primary snapshot containing deleted files.
            savedIndex=null;lastCompleteIndexEpoch=-1;checkedSession=false
            saveJob?.cancel()
            saveJob=viewModelScope.launch(Dispatchers.IO){persistence.withLock{store.clear()}}
        }else savedIndex=oldSaved
        val current=next.values.toList().asReversed().first{directory==it.root.directory || it.folders.containsKey(directory)}
        mutable.value=ScanState(directory,snapshot,scanId=++generation,fresh=true,partialRefresh=current.root.directory in partialRoots)
    }

    private fun persist(result:IndexedScan){
        saveJob?.cancel()
        saveJob=viewModelScope.launch(Dispatchers.IO){
            persistence.withLock { try{store.save(result)}catch(e:CancellationException){throw e}catch(_:Exception){} }
        }
    }
    private fun clearIndexes(){
        saveJob?.cancel();backgroundJob?.cancel()
        cache.clear();indexes.clear();partialRoots.clear();savedIndex=null;diskChecked=true;lastCompleteIndexEpoch=-1
        // A queued clear follows any in-flight write, so stale data is not restored.
        saveJob=viewModelScope.launch(Dispatchers.IO){persistence.withLock{store.clear()}}
    }
    internal fun pauseSessionCheck(){
        backgroundJob?.cancel()
    }

    fun checkSession() {
        if(shizukuGranted()||privilegedIndex)return
        if(checkedSession || backgroundJob?.isActive==true || history.scannedAt==0L || mutable.value.running)return
        val excluded=exclusions.absolute()
        val existing=savedIndex ?: indexes[primary]
        backgroundJob=viewModelScope.launch{
            try{
                val prior=existing ?: withContext(Dispatchers.IO){persistence.withLock{store.load()}}
                if(prior!=null && savedIndex==null && indexes[primary]==null){savedIndex=prior;diskChecked=true}
                val result=withContext(Dispatchers.IO){scanner.scanIndexed(primary,excluded,previous=prior)}
                if(!result.root.rootUnreadable){
                    // Publish only a completed reconciliation; foreground navigation
                    // can cancel idle work without discarding the previous index.
                    checkedSession=true
                    lastCompleteIndexAt=android.os.SystemClock.elapsedRealtime();lastCompleteIndexEpoch=catalogEpoch
                    history.record(result.root,System.nanoTime())
                    indexes.clear();cache.clear();partialRoots.clear()
                    indexes[primary]=result
                    cache[primary]=result.root
                    savedIndex=null;diskChecked=true
                    persist(result)
                    // Leave an already displayed saved snapshot read-only until navigation
                    // or an explicit refresh, so a selection never silently changes scope.
                }
            }catch(e:CancellationException){throw e}catch(_:Exception){}
        }
    }

    fun invalidate() {
        invalidateFileCatalog()
        ++generation
        job?.cancel()
        largestJob?.cancel()
        clearIndexes()
        mutable.value=ScanState()
    }

    fun cancel() {
        if (!mutable.value.running) return
        ++generation
        job?.cancel()
        mutable.value = mutable.value.copy(running = false, error = "Scan cancelled", scanId = generation)
    }
}
