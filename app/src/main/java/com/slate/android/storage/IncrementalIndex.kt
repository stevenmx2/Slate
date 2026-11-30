// SPDX-License-Identifier: GPL-3.0-only
package com.slate.android.storage

import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Refresh a measured subtree without reading unrelated folders. The rest of
// the index remains a snapshot of its previous scan, not a live filesystem view.
internal suspend fun IndexedScan.replaceSubtree(replacement:IndexedScan):IndexedScan? {
    val context=currentCoroutineContext()
    val target=replacement.root.directory
    val base=root.directory
    if(target==base || !target.toPath().startsWith(base.toPath()) || replacement.root.rootUnreadable)return null
    if(!folders.containsKey(target) || (replacement.root.entries.any{it.directory && it.skipped==0L} && replacement.folders.isEmpty()))return null
    val updated=HashMap<File,Snapshot>()
    for((file,snapshot) in folders){
        context.ensureActive()
        if(!file.toPath().startsWith(target.toPath()))updated[file]=snapshot
    }
    updated.putAll(replacement.folders)
    updated[target]=replacement.root.copy(largestFiles=emptyList())
    var child=target
    var current=replacement.root
    var newRoot=root
    while(child!=base){
        context.ensureActive()
        val parent=child.parentFile ?: return null
        val old=if(parent==base)root else updated[parent] ?: return null
        if(old.entries.none{it.file==child && it.directory})return null
        val entries=old.entries.map{entry->
            if(entry.file==child)entry.copy(bytes=current.bytes,files=current.files,skipped=current.skipped)else entry
        }.sortedByDescending{it.bytes}
        current=old.copy(entries=entries,largestFiles=emptyList())
        if(parent==base)newRoot=current else updated[parent]=current
        child=parent
    }
    // Reject incomplete/over-limit indexes rather than producing misleading totals.
    var count=newRoot.entries.size.toLong()
    for(snapshot in updated.values){
        context.ensureActive()
        count+=snapshot.entries.size
        if(count>150_000)return null
        if(snapshot.entries.any{it.directory && it.skipped==0L && !updated.containsKey(it.file)})return null
    }
    if(newRoot.entries.any{it.directory && it.skipped==0L && !updated.containsKey(it.file)})return null
    val all=IndexedScan(newRoot,updated)
    return all.copy(root=newRoot.copy(largestFiles=all.largestUnder(newRoot)))
}

/** Remove confirmed deletions from a complete index, without walking storage again. */
internal suspend fun IndexedScan.removeDeleted(targets:Set<File>):IndexedScan? {
    val context=currentCoroutineContext()
    val base=root.directory
    if(root.rootUnreadable || base in targets)return null
    val relevant=targets.filter{it.toPath().startsWith(base.toPath())}.toSet()
    if(relevant.isEmpty())return this
    // An over-limit index has no retained descendants. Never guess their totals.
    fun complete(snapshot:Snapshot)=snapshot.entries.none{it.directory && !folders.containsKey(it.file)}
    if(!complete(root))return null
    for(snapshot in folders.values){context.ensureActive();if(!complete(snapshot))return null}
    val updated=HashMap(folders)
    val affected=HashSet<File>()
    for(target in relevant){
        context.ensureActive()
        var parent=target.parentFile ?: return null
        val original=if(parent==base)root else folders[parent] ?: return null
        if(original.entries.none{it.file==target})return null
        while(parent.toPath().startsWith(base.toPath())){
            affected.add(parent)
            if(parent==base)break
            parent=parent.parentFile ?: return null
        }
    }
    // Remove descendants of deleted directories, then rebuild only their ancestors.
    val removed=HashSet<File>()
    for(folder in folders.keys){
        context.ensureActive()
        var cursor:File?=folder
        while(cursor!=null && cursor!=base){
            if(cursor in relevant){removed.add(folder);break}
            cursor=cursor.parentFile
        }
    }
    removed.forEach{updated.remove(it)}
    var newRoot=root
    for(folder in affected.sortedByDescending{it.toPath().nameCount}){
        context.ensureActive()
        if(folder in removed)continue
        val old=if(folder==base)root else updated[folder] ?: return null
        val entries=old.entries.filterNot{it.file in relevant}.map{entry->
            if(entry.directory && entry.file in affected){
                val child=updated[entry.file] ?: return null
                entry.copy(bytes=child.bytes,files=child.files,skipped=child.skipped)
            }else entry
        }.sortedWith(compareByDescending<Entry>{it.bytes}.thenBy{it.file.path})
        val snapshot=old.copy(entries=entries,largestFiles=emptyList())
        if(folder==base)newRoot=snapshot else updated[folder]=snapshot
    }
    val result=IndexedScan(newRoot,updated)
    return result.copy(root=newRoot.copy(largestFiles=result.largestUnder(newRoot)))
}
