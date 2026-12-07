// SPDX-License-Identifier: GPL-3.0-only
package com.slate.android

import android.media.MediaScannerConnection
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.slate.android.storage.*
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.*

internal data class CatalogFile(val root:File,val entry:Entry)
internal data class FileCatalog(val files:List<CatalogFile>,val incomplete:Boolean)
internal suspend fun buildFileCatalog(volumes:List<Volume>,index:IndexedScan?):FileCatalog{
    val ctx=currentCoroutineContext()
    val output=ArrayList<CatalogFile>()
    var incomplete=false
    fun allowed(root:File,file:File)=!protectedAppPath(file.toPath()) &&
        !(file.parentFile==File(root,"Android") && file.name in setOf("data","obb"))
    for(volume in volumes.distinctBy{it.root.path}){
        ctx.ensureActive()
        val root=volume.root
        val indexed=index?.takeIf{it.root.directory==root && !it.root.rootUnreadable}
        if(indexed!=null){
            val pending=ArrayDeque<Iterator<Entry>>()
            pending.add(indexed.root.entries.iterator())
            val start=output.size
            var complete=true
            while(pending.isNotEmpty()){
                ctx.ensureActive()
                val iter=pending.last()
                if(!iter.hasNext()){pending.removeLast();continue}
                val e=iter.next()
                if(!allowed(root,e.file))continue
                if(e.skipped>0L){complete=false;break}
                if(e.directory){
                    val children=indexed.folders[e.file]
                    if(children==null && e.files>0L){complete=false;break}
                    if(children!=null)pending.add(children.entries.iterator())
                }else if(e.files==1L)output.add(CatalogFile(root,e))
            }
            if(complete)continue
            output.subList(start,output.size).clear()
        }
        val pending=ArrayDeque<File>()
        pending.add(root)
        while(pending.isNotEmpty()){
            ctx.ensureActive()
            val folder=pending.removeLast()
            val native=com.slate.android.storage.NativeDirectory.list(folder)
            if(native!=null){for(row in native){ctx.ensureActive();if(!allowed(root,row.file))continue;if(row.isDirectory)pending.add(row.file)else if(row.isRegularFile)output.add(CatalogFile(root,Entry(row.file,false,row.size,1,0,row.modified)))else if(row.kind==0)incomplete=true};continue}
            val children=runCatching{folder.listFiles()}.getOrNull()
            if(children==null){incomplete=true;continue}
            for(file in children){
                ctx.ensureActive()
                if(!allowed(root,file))continue
                val attrs=runCatching{Files.readAttributes(file.toPath(),BasicFileAttributes::class.java,NOFOLLOW_LINKS)}.getOrNull()
                if(attrs==null){incomplete=true;continue}
                if(attrs.isDirectory)pending.add(file)
                else if(attrs.isRegularFile)output.add(CatalogFile(root,Entry(file,false,attrs.size(),1,0,attrs.lastModifiedTime().toMillis())))
            }
        }
    }
    return FileCatalog(output,incomplete)
}

@Composable
internal fun categoryTitle(category:FileCategory)=if(category==FileCategory.INSTALLERS)stringResource(R.string.files_apks)else tr(category.label)
internal fun categoryIcon(category:FileCategory)=when(category){
    FileCategory.INSTALLERS->R.drawable.ic_file_apk
    FileCategory.IMAGES->R.drawable.ic_device_camera
    FileCategory.VIDEOS->R.drawable.ic_file_video
    FileCategory.AUDIO->R.drawable.ic_file_audio
    FileCategory.ARCHIVES->R.drawable.ic_file_archive
    else->R.drawable.ic_storage_file
}

private data class CatalogSummary(
    val grouped:Map<FileCategory,List<CatalogFile>> = emptyMap(),
    val sizes:Map<FileCategory,Long> = emptyMap(),
    val recent:List<CatalogFile> = emptyList()
)

@Composable
internal fun FilesOverview(granted:Boolean,volumes:List<Volume>,catalog:FileCatalog?,request:()->Unit,onRefresh:()->Unit,onOpenFolder:(File,File)->Unit,onChanged:()->Unit,initialPage:String="",onMenu:()->Unit={},bookmarks:List<String> = emptyList(),onOpenBookmark:(String)->Unit={},sources:List<String> = emptyList(),onSource:(String)->Unit={},onAddSource:()->Unit={}){
    val context=LocalContext.current
    val compact=useTopNavigation()
    val scope=rememberCoroutineScope()
    var page by rememberSaveable{mutableStateOf(initialPage)}
    if(page=="installed_apps"){InstalledAppsBrowser(onBack={page=""});return}
    var query by rememberSaveable{mutableStateOf("")}
    var sort by rememberSaveable{mutableIntStateOf(0)}
    var selected by remember{mutableStateOf<CatalogFile?>(null)}
    var marked by remember{mutableStateOf<Set<String>>(emptySet())}
    var delete by remember{mutableStateOf(false)}
    var batchDelete by remember{mutableStateOf(false)}
    var busy by remember{mutableStateOf(false)}
    var failed by remember{mutableStateOf(false)}
    var viewer by remember{mutableStateOf<CatalogFile?>(null)}
    var apkChoice by remember{mutableStateOf<CatalogFile?>(null)}
    var viewerTab by remember{mutableIntStateOf(0)}
    fun open(item:CatalogFile){if(canViewSlateFile(item.root,item.entry.file)){if(item.entry.file.extension.equals("apk",true))apkChoice=item else{viewerTab=0;viewer=item}}else if(!openSharedFile(context,item.root,item.entry.file,false))failed=true}
    fun tap(item:CatalogFile){
        val path=item.entry.file.path
        if(marked.isNotEmpty())marked=if(path in marked)marked-path else marked+path
        else open(item)
    }
    fun toggleMark(item:CatalogFile){
        val path=item.entry.file.path
        marked=if(path in marked)marked-path else marked+path
    }
    apkChoice?.let{item->SlateApkActions(item.root,item.entry.file,onClose={apkChoice=null},onInspect={viewerTab=it;apkChoice=null;viewer=item})}
    val summary by produceState(CatalogSummary(),catalog){
        value=withContext(Dispatchers.Default){
            val all=catalog?.files.orEmpty()
            if(all.isEmpty())return@withContext CatalogSummary()
            val groups=HashMap<FileCategory,ArrayList<CatalogFile>>(FileCategory.entries.size)
            val sizes=HashMap<FileCategory,Long>(FileCategory.entries.size)
            val topRecent=ArrayList<CatalogFile>(8)
            var minRecentTime=Long.MAX_VALUE
            var minRecentIdx=0
            for(item in all){
                val cat=fileCategory(item.entry.file.extension)
                groups.getOrPut(cat){ArrayList()}.add(item)
                sizes[cat]=(sizes[cat]?:0L)+item.entry.bytes
                val mod=item.entry.modified
                if(topRecent.size<8){
                    topRecent.add(item)
                    if(mod<minRecentTime){minRecentTime=mod;minRecentIdx=topRecent.lastIndex}
                }else if(mod>minRecentTime){
                    topRecent[minRecentIdx]=item
                    minRecentTime=Long.MAX_VALUE
                    for(i in topRecent.indices){
                        val t=topRecent[i].entry.modified
                        if(t<minRecentTime){minRecentTime=t;minRecentIdx=i}
                    }
                }
            }
            topRecent.sortByDescending{it.entry.modified}
            CatalogSummary(groups,sizes,topRecent)
        }
    }
    val grouped=summary.grouped
    val categorySizes=summary.sizes
    val recent=summary.recent
    val chosen=FileCategory.entries.firstOrNull{it.name==page}
    val visible by produceState<List<CatalogFile>>(emptyList(),catalog,grouped,page,query,sort){
        value=withContext(Dispatchers.Default){
            val source=if(chosen!=null)grouped[chosen].orEmpty()else catalog?.files.orEmpty()
            val filtered=if(query.isBlank())source else source.filter{it.entry.file.name.contains(query,true)||it.entry.file.parent.orEmpty().contains(query,true)}
            when(sort){1->filtered.sortedByDescending{it.entry.bytes};2->filtered.sortedBy{it.entry.file.name.lowercase()};else->filtered.sortedByDescending{it.entry.modified}}
        }
    }
    val activeList=if(page.isEmpty())recent else visible
    val chosenFiles=remember(marked,activeList){if(marked.isEmpty())emptyList()else activeList.filter{it.entry.file.path in marked}}
    LaunchedEffect(marked,activeList){if(marked.isNotEmpty()&&chosenFiles.isEmpty())marked=emptySet()}
    val homeScroll=rememberLazyListState()
    val storageScroll=rememberLazyListState()
    val categoryScroll=rememberLazyListState()
    val resultScroll=key(page){rememberLazyListState()}
    viewer?.let{item->val before=remember(item){Triple(item.entry.file.length(),item.entry.file.lastModified(),item.entry.file.parentFile?.lastModified())};SlateFileViewer(item.root,item.entry.file,onClose={viewer=null;scope.launch{val f=item.entry.file;if(withContext(Dispatchers.IO){before!=Triple(f.length(),f.lastModified(),f.parentFile?.lastModified())})onChanged()}},onExternal={openSharedFile(context,item.root,item.entry.file,false)},initialApkTab=viewerTab);return}
    fun leave(){page="";query="";selected=null;marked=emptySet();failed=false}
    BackHandler(marked.isNotEmpty()||page.isNotEmpty()||busy){if(!busy){if(marked.isNotEmpty())marked=emptySet()else leave()}}
    Column(Modifier.fillMaxSize()){
        if(marked.isNotEmpty()){
            Row(Modifier.fillMaxWidth().padding(horizontal=4.dp).heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically){
                IconButton(onClick={marked=emptySet()},enabled=!busy){Icon(Icons.Default.Close,tr("Close"))}
                Column(Modifier.weight(1f)){
                    Text(chosenFiles.size.toString(),style=MaterialTheme.typography.titleMedium)
                    Text(Formatter.formatFileSize(context,chosenFiles.sumOf{it.entry.bytes}),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
                }
                IconButton(onClick={val all=activeList.map{it.entry.file.path}.toSet();marked=if(marked==all)emptySet()else all},enabled=!busy&&activeList.isNotEmpty()){Icon(painterResource(R.drawable.ic_browser_select),stringResource(R.string.cache_select_all))}
                IconButton(onClick={if(!shareMultipleFiles(context,chosenFiles.map{it.root to it.entry.file}))failed=true},enabled=!busy&&chosenFiles.isNotEmpty()){Icon(Icons.Default.Share,tr("Share"))}
                IconButton(onClick={batchDelete=true},enabled=!busy&&chosenFiles.isNotEmpty()){Icon(Icons.Default.Delete,tr("Delete"))}
            }
        }else Row(Modifier.fillMaxWidth().padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically){
            if(page.isNotEmpty())IconButton(onClick={leave()},enabled=!busy){Icon(Icons.Default.ArrowBack,tr("Back"))}
            else IconButton(onClick=onMenu,enabled=!busy){Icon(Icons.Default.Menu,stringResource(R.string.file_volumes))}
            Text(if(chosen!=null)categoryTitle(chosen)else if(page=="search")stringResource(R.string.file_search)else if(page=="recent")stringResource(R.string.files_recent)else if(page=="all")stringResource(R.string.browser_all_files)else stringResource(R.string.browser_home),Modifier.weight(1f).padding(start=8.dp),style=MaterialTheme.typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
            if(page.isEmpty())IconButton(onClick={page="installed_apps"}){Icon(painterResource(R.drawable.ic_file_apk),tr("Installed apps"))}
            if(granted&&page.isEmpty())IconButton(onClick={page="search"}){Icon(Icons.Default.Search,stringResource(R.string.file_search))}
            IconButton(onClick=onRefresh,enabled=granted&&!busy){Icon(Icons.Default.Refresh,tr("Refresh"))}
        }
        if(!granted){
            Text(tr("Storage access"),Modifier.padding(16.dp))
            Button(onClick=request,modifier=Modifier.padding(horizontal=16.dp)){Text(tr("Grant access"))}
            if(shizukuGranted())volumes.firstOrNull()?.let{volume->
                listOf("Android/data","Android/obb").forEach{relative->TextButton(onClick={onOpenFolder(volume.root,File(volume.root,relative))}){Text(relative)}}
            }
            Text(stringResource(R.string.browser_connections),Modifier.padding(horizontal=16.dp,vertical=6.dp),style=MaterialTheme.typography.titleMedium)
            LazyColumn(Modifier.weight(1f)){items(sources,key={"source:"+it}){source->StorageConnectionRow(source){onSource(source)}};item{TextButton(onClick=onAddSource){Icon(Icons.Default.Add,null);Spacer(Modifier.width(6.dp));Text(stringResource(R.string.browser_add_storage))}}}
            return@Column
        }
        DelayedBrowserProgress(catalog==null||busy)
        if(failed)Text(stringResource(R.string.file_failed),Modifier.padding(12.dp),color=MaterialTheme.colorScheme.error)
        if(page.isEmpty()&&compact){
            Row(Modifier.weight(1f).fillMaxWidth().padding(horizontal=12.dp),horizontalArrangement=Arrangement.spacedBy(12.dp)){
                LazyColumn(Modifier.weight(1f),state=storageScroll,verticalArrangement=Arrangement.spacedBy(2.dp)){
                    item{Text(tr("Storage"),Modifier.padding(vertical=6.dp),style=MaterialTheme.typography.titleSmall)}
                    items(volumes,key={it.root.path}){volume->
                        val space by produceState<Pair<Long,Long>?>(null,volume.root){value=withContext(Dispatchers.IO){runCatching{val stat=android.os.StatFs(volume.root.path);(stat.totalBytes-stat.availableBytes).coerceAtLeast(0L) to stat.totalBytes}.getOrNull()}}
                        Row(Modifier.fillMaxWidth().clickable{onOpenFolder(volume.root,volume.root)}.heightIn(min=44.dp).padding(vertical=4.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                            Icon(painterResource(R.drawable.ic_device_storage),null,Modifier.size(22.dp));Column(Modifier.weight(1f)){Text(tr(volume.label),style=MaterialTheme.typography.bodyMedium);space?.let{Text(Formatter.formatFileSize(context,it.first)+" / "+Formatter.formatFileSize(context,it.second),style=MaterialTheme.typography.bodySmall)}};Icon(Icons.Default.KeyboardArrowRight,null)
                        }
                    }
                    item{Text(stringResource(R.string.browser_connections),Modifier.padding(vertical=6.dp),style=MaterialTheme.typography.titleSmall)}
                    items(sources,key={"source:"+it}){source->StorageConnectionRow(source){onSource(source)}}
                    item{TextButton(onClick=onAddSource){Icon(Icons.Default.Add,null);Spacer(Modifier.width(6.dp));Text(stringResource(R.string.browser_add_storage))}}
                    if(bookmarks.isNotEmpty()){item{Text(stringResource(R.string.browser_favorites),Modifier.padding(vertical=6.dp),style=MaterialTheme.typography.titleSmall)};items(bookmarks){key->Text(File(key.substringAfter('\n')).name,Modifier.fillMaxWidth().clickable{onOpenBookmark(key)}.padding(vertical=8.dp))}}
                }
                LazyColumn(Modifier.weight(1.5f),state=categoryScroll,verticalArrangement=Arrangement.spacedBy(3.dp)){
                    item{Text(stringResource(R.string.files_categories),Modifier.padding(vertical=6.dp),style=MaterialTheme.typography.titleSmall)}
                    items(listOf(FileCategory.INSTALLERS,FileCategory.DOCUMENTS,FileCategory.IMAGES,FileCategory.VIDEOS,FileCategory.AUDIO,FileCategory.ARCHIVES,FileCategory.OTHER).chunked(2)){pair->Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                        pair.forEach{category->Surface(Modifier.weight(1f).clickable{page=category.name;query="";marked=emptySet()},shape=MaterialTheme.shapes.medium,color=MaterialTheme.colorScheme.surfaceContainerLow){Row(Modifier.padding(8.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){Icon(painterResource(categoryIcon(category)),null,Modifier.size(20.dp),tint=MaterialTheme.colorScheme.primary);Column(Modifier.weight(1f)){Text(categoryTitle(category),style=MaterialTheme.typography.labelLarge,maxLines=2);Text(if(catalog==null)"—"else stringResource(R.string.file_items,grouped[category].orEmpty().size),style=MaterialTheme.typography.labelSmall)}}}}
                        if(pair.size==1)Spacer(Modifier.weight(1f))
                    }}
                    item{TextButton(onClick={page="recent";sort=0;marked=emptySet()}){Text(stringResource(R.string.files_recent))}}
                    items(recent,key={it.entry.file.path}){file->CatalogRow(file,selected=file.entry.file.path in marked,selectionMode=marked.isNotEmpty(),enabled=!busy,onClick={tap(file)},onLongClick={toggleMark(file)},onMenu={selected=file})}
                }
            }
        }else if(page.isEmpty()){
            LazyColumn(Modifier.weight(1f),state=homeScroll,contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
                item{Text(tr("Storage"),style=MaterialTheme.typography.titleMedium)}
                items(volumes,key={it.root.path}){volume->
                    val space by produceState<Pair<Long,Long>?>(null,volume.root){value=withContext(Dispatchers.IO){runCatching{val stat=android.os.StatFs(volume.root.path);(stat.totalBytes-stat.availableBytes).coerceAtLeast(0L) to stat.totalBytes}.getOrNull()}}
                    ListItem(headlineContent={Text(tr(volume.label))},leadingContent={Icon(painterResource(R.drawable.ic_device_storage),null)},supportingContent={
                        space?.let{(used,total)->Text(Formatter.formatFileSize(context,used)+" / "+Formatter.formatFileSize(context,total))}
                    },trailingContent={Icon(Icons.Default.KeyboardArrowRight,null)},modifier=Modifier.clickable{onOpenFolder(volume.root,volume.root)})
                }
                item{Text(stringResource(R.string.browser_connections),style=MaterialTheme.typography.titleMedium)}
                items(sources,key={"source:"+it}){source->StorageConnectionRow(source){onSource(source)}}
                item{TextButton(onClick=onAddSource){Icon(Icons.Default.Add,null);Spacer(Modifier.width(6.dp));Text(stringResource(R.string.browser_add_storage))}}
                item{Text(stringResource(R.string.files_categories),style=MaterialTheme.typography.titleMedium)}
                val categories=listOf(FileCategory.INSTALLERS,FileCategory.DOCUMENTS,FileCategory.IMAGES,FileCategory.VIDEOS,FileCategory.AUDIO,FileCategory.ARCHIVES,FileCategory.OTHER)
                items(categories.chunked(2)){pair->
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)){
                        for(category in pair){
                            val files=grouped[category].orEmpty()
                            val size=categorySizes[category]?:0L
                            Surface(Modifier.weight(1f).clickable{page=category.name;query="";marked=emptySet()},shape=MaterialTheme.shapes.large,color=MaterialTheme.colorScheme.surfaceContainerLow){
                                Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
                                    Row(verticalAlignment=Alignment.CenterVertically){
                                        Icon(painterResource(categoryIcon(category)),null,Modifier.size(24.dp),tint=MaterialTheme.colorScheme.primary)
                                        Spacer(Modifier.weight(1f))
                                        Text(if(catalog==null)"—" else Formatter.formatFileSize(context,size),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Text(categoryTitle(category),style=MaterialTheme.typography.titleSmall)
                                    Text(if(catalog==null)"—" else stringResource(R.string.file_items,files.size),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        if(pair.size==1)Spacer(Modifier.weight(1f))
                    }
                }
                if(catalog?.incomplete==true)item{Text(stringResource(R.string.files_partial),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}
                if(bookmarks.isNotEmpty()){
                    item{Text(stringResource(R.string.browser_favorites),style=MaterialTheme.typography.titleMedium)}
                    items(bookmarks){key->ListItem(headlineContent={Text(File(key.substringAfter('\n')).name)},leadingContent={Icon(painterResource(R.drawable.ic_storage_folder),null)},modifier=Modifier.clickable{onOpenBookmark(key)})}
                }
                item{
                    Row(verticalAlignment=Alignment.CenterVertically){
                        Text(stringResource(R.string.files_recent),Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
                        if(recent.isNotEmpty())TextButton(onClick={page="recent";sort=0;marked=emptySet()}){Text(stringResource(R.string.files_view_all))}
                    }
                }
                items(recent,key={it.entry.file.path}){file->CatalogRow(file,selected=file.entry.file.path in marked,selectionMode=marked.isNotEmpty(),enabled=!busy,onClick={tap(file)},onLongClick={toggleMark(file)},onMenu={selected=file})}
            }
        }else{
            OutlinedTextField(query,{query=it},Modifier.fillMaxWidth().padding(horizontal=16.dp),singleLine=true,leadingIcon={Icon(Icons.Default.Search,null)},placeholder={Text(stringResource(R.string.file_search))})
            Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically){
                Text(stringResource(R.string.file_items,visible.size),Modifier.weight(1f),style=MaterialTheme.typography.labelMedium)
                IconButton(onClick={val all=visible.map{it.entry.file.path}.toSet();marked=if(marked==all)emptySet()else all},enabled=!busy&&visible.isNotEmpty()){Icon(painterResource(R.drawable.ic_browser_select),stringResource(R.string.cache_select_all))}
                TextButton(onClick={sort=(sort+1)%3}){Text(stringResource(listOf(R.string.file_sort_date,R.string.file_sort_size,R.string.file_sort_name)[sort]))}
            }
            if(visible.isEmpty()&&catalog!=null)Text(stringResource(R.string.file_empty),Modifier.padding(16.dp))
            LazyColumn(Modifier.weight(1f),state=resultScroll){
                items(visible,key={it.entry.file.path}){file->
                    CatalogRow(file,selected=file.entry.file.path in marked,selectionMode=marked.isNotEmpty(),enabled=!busy,onClick={tap(file)},onLongClick={toggleMark(file)},onMenu={selected=file})
                }
            }
        }
    }
    if(batchDelete){
        val targets=chosenFiles
        AlertDialog(onDismissRequest={if(!busy)batchDelete=false},title={Text(tr("Delete"))},text={Text(stringResource(R.string.file_recursive_delete,targets.size))},dismissButton={TextButton(onClick={batchDelete=false}){Text(tr("Cancel"))}},confirmButton={
            TextButton(enabled=!busy&&targets.isNotEmpty(),onClick={
                busy=true;batchDelete=false
                scope.launch{
                    try{
                        val deletedPaths=withContext(Dispatchers.IO){
                            val paths=ArrayList<String>(targets.size)
                            withFileOperations(context,false){ops->
                                for(item in targets){
                                    val f=item.entry.file
                                    if(safeFile(item.root,f)&&f.isFile&&f.length()==item.entry.bytes&&f.lastModified()==item.entry.modified){
                                        ops.delete(item.root,f,false)
                                        paths.add(f.path)
                                    }
                                }
                            }
                            if(paths.isNotEmpty())MediaScannerConnection.scanFile(context,paths.toTypedArray(),null,null)
                            paths
                        }
                        if(deletedPaths.size<targets.size)failed=true
                        marked=emptySet()
                        onChanged()
                    }catch(e:CancellationException){throw e}catch(_:Exception){failed=true}finally{busy=false}
                }
            }){Text(tr("Delete"))}
        })
    }
    selected?.let{file->
        val entry=file.entry
        if(delete)AlertDialog(onDismissRequest={if(!busy)delete=false},title={Text(tr("Delete"))},text={Text(stringResource(R.string.file_recursive_delete,1)+"\n\n"+entry.file.name)},dismissButton={TextButton(onClick={delete=false}){Text(tr("Cancel"))}},confirmButton={
            TextButton(enabled=!busy,onClick={
                busy=true;delete=false;selected=null
                scope.launch{
                    try{withContext(Dispatchers.IO){withFileOperations(context,false){ops->check(safeFile(file.root,entry.file)&&entry.file.isFile&&entry.file.length()==entry.bytes&&entry.file.lastModified()==entry.modified);ops.delete(file.root,entry.file,false)};MediaScannerConnection.scanFile(context,arrayOf(entry.file.path),null,null)};onChanged()}
                    catch(e:CancellationException){throw e}catch(_:Exception){failed=true}finally{busy=false}
                }
            }){Text(tr("Delete"))}
        })
        else{
            val info by produceState<ApkDetails?>(null,entry.file.path,entry.modified){if(entry.file.extension.equals("apk",true))value=readApkDetails(context,entry.file)}
            AlertDialog(onDismissRequest={selected=null},title={Text(info?.label?:entry.file.name,maxLines=2,overflow=TextOverflow.Ellipsis)},text={
                Column{
                    Text(entry.file.path,style=MaterialTheme.typography.bodySmall)
                    Text(Formatter.formatFileSize(context,entry.bytes))
                    info?.let{apk->
                        Text(apk.packageName,style=MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.files_version,apk.version,apk.code))
                        Text(stringResource(when{apk.installedCode==null->R.string.files_not_installed;apk.code>apk.installedCode->R.string.files_newer;apk.code<apk.installedCode->R.string.files_older;else->R.string.files_installed}))
                    }
                    TextButton(onClick={if(!openSharedFile(context,file.root,entry.file,false))failed=true;selected=null}){Text(stringResource(if(entry.file.extension.equals("apk",true))R.string.files_install else R.string.files_open))}
                    TextButton(onClick={entry.file.parentFile?.let{onOpenFolder(file.root,it)};selected=null}){Text(stringResource(R.string.files_location))}
                    TextButton(onClick={if(!openSharedFile(context,file.root,entry.file,true))failed=true;selected=null}){Text(tr("Share"))}
                    TextButton(onClick={delete=true}){Text(tr("Delete"),color=MaterialTheme.colorScheme.error)}
                }
            },confirmButton={TextButton(onClick={selected=null}){Text(tr("Close"))}})
        }
    }
}
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CatalogRow(file:CatalogFile,selected:Boolean,selectionMode:Boolean,enabled:Boolean,onClick:()->Unit,onLongClick:()->Unit,onMenu:()->Unit){
    val context=LocalContext.current
    val e=file.entry
    val apk by produceState<ApkDetails?>(null,e.file.path,e.modified){if(e.file.extension.equals("apk",true))value=readApkSummary(context,e.file)}
    Row(Modifier.fillMaxWidth().background(if(selected)MaterialTheme.colorScheme.secondaryContainer else Color.Transparent).combinedClickable(enabled=enabled,onClick=onClick,onLongClick=onLongClick).heightIn(min=64.dp).padding(start=12.dp,end=4.dp,top=6.dp,bottom=6.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
        FilePreview(e,Modifier.size(38.dp),MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f)){
            Text(apk?.label?:e.file.name,maxLines=1,overflow=TextOverflow.Ellipsis)
            Text(listOfNotNull(apk?.version?.takeIf{it.isNotBlank()},e.file.parentFile?.name,Formatter.formatFileSize(context,e.bytes)).joinToString(" · "),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
        }
        if(selectionMode)Checkbox(checked=selected,onCheckedChange={onClick()},enabled=enabled)
        else IconButton(onClick=onMenu,enabled=enabled){Icon(Icons.Default.MoreVert,null)}
    }
}
