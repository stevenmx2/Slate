// SPDX-License-Identifier: GPL-3.0-only
package com.slate.android

import android.graphics.Typeface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.slate.android.storage.protectedAppPath
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.langs.textmate.TextMateLanguage
import io.github.rosemoe.sora.langs.textmate.TextMateColorScheme
import io.github.rosemoe.sora.langs.textmate.registry.ThemeRegistry
import io.github.rosemoe.sora.text.LineSeparator
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.EditorSearcher
import io.github.rosemoe.sora.widget.schemes.SchemeDarcula
import kotlinx.coroutines.*
import org.eclipse.tm4e.core.registry.IGrammarSource
import org.eclipse.tm4e.core.registry.IThemeSource
import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

private const val EDITOR_LIMIT = 8 * 1024 * 1024
internal data class EditorDocument(val text:String,val charset:Charset,val bom:ByteArray,val digest:ByteArray) {
    fun encode(value:String):ByteArray {
        val bytes=charset.newEncoder().encode(CharBuffer.wrap(value))
        val result=ByteArray(bom.size+bytes.remaining())
        bom.copyInto(result)
        bytes.get(result,bom.size,bytes.remaining())
        require(result.size<=EDITOR_LIMIT){"Document exceeds the 8 MB editing limit"}
        return result
    }
}
private fun digest(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes)
internal fun decodeEditorDocument(bytes:ByteArray):EditorDocument {
    require(bytes.size<=EDITOR_LIMIT){"Document exceeds the 8 MB editing limit"}
    fun starts(vararg prefix:Int)=bytes.size>=prefix.size&&prefix.indices.all{(bytes[it].toInt() and 255)==prefix[it]}
    val (charset,skip)=when {
        starts(255,254,0,0)->Charset.forName("UTF-32LE") to 4
        starts(0,0,254,255)->Charset.forName("UTF-32BE") to 4
        starts(239,187,191)->Charsets.UTF_8 to 3
        starts(255,254)->Charsets.UTF_16LE to 2
        starts(254,255)->Charsets.UTF_16BE to 2
        else->Charsets.UTF_8 to 0
    }
    val decoded=runCatching{charset.newDecoder().decode(ByteBuffer.wrap(bytes,skip,bytes.size-skip)).toString()}
    val actual=if(decoded.isSuccess)charset else if(skip==0)Charset.forName("windows-1252") else throw decoded.exceptionOrNull()!!
    val text=decoded.getOrElse{actual.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()}
    require('\u0000' !in text){"Binary or unsupported text encoding"}
    return EditorDocument(text,actual,bytes.copyOfRange(0,skip),digest(bytes))
}
private fun readEditorDocument(file:File):EditorDocument {
    require(file.length()<=EDITOR_LIMIT){"Document exceeds the 8 MB editing limit"}
    val bytes=file.inputStream().buffered().use{input->
        val out=java.io.ByteArrayOutputStream()
        val buffer=ByteArray(32*1024)
        while(true){
            val n=input.read(buffer)
            if(n<0)break
            require(out.size()+n<=EDITOR_LIMIT){"Document exceeds the 8 MB editing limit"}
            out.write(buffer,0,n)
        }
        out.toByteArray()
    }
    return decodeEditorDocument(bytes)
}
private fun saveEditorDocument(root:File,file:File,old:EditorDocument,value:String):EditorDocument {
    check(safeFile(root,file)&&!protectedAppPath(file.toPath())&&file.isFile&&file.canWrite()&&!Files.isSymbolicLink(file.toPath())){"File is read-only"}
    check(readEditorDocument(file).digest.contentEquals(old.digest)){"File changed outside Slate. Reload before saving."}
    val bytes=old.encode(value)
    val temp=Files.createTempFile(file.parentFile!!.toPath(),".slate-edit-",".tmp")
    try {
        java.io.FileOutputStream(temp.toFile()).use{it.write(bytes);it.fd.sync()}
        // Never truncate the original. If atomic replacement is unavailable, leave it intact.
        check(safeFile(root,file)&&!Files.isSymbolicLink(file.toPath())&&readEditorDocument(file).digest.contentEquals(old.digest)){"File changed outside Slate"}
        Files.move(temp,file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
    } finally {Files.deleteIfExists(temp)}
    return old.copy(text=value,digest=digest(bytes))
}
private fun grammarFor(file:File)=when(file.extension.lowercase()){
    "ini","cfg","conf","properties","toml","desktop","reg","yaml","yml"->"config"
    "json"->"json"
    "xml","html"->"markup"
    "py","sh","ps1","rb","smali","cmake"->"script"
    "java","kt","kts","c","cpp","h","hpp","js","jsx","ts","tsx","css","rs","go","lua","php","sql","gradle","bat"->"code"
    "diff","patch"->"diff"
    else->"plain"
}
private fun installSyntax(editor:CodeEditor,file:File,dark:Boolean){
    val context=editor.context
    if(dark)editor.setColorScheme(SchemeDarcula())
    val grammar=grammarFor(file)
    if(grammar=="plain")return
    runCatching {
        val grammarSource=IGrammarSource.fromInputStream(context.assets.open("code-editor/$grammar.json"),"$grammar.json",Charsets.UTF_8)
        val theme=if(dark)"dark" else "light"
        val themeSource=IThemeSource.fromInputStream(context.assets.open("code-editor/$theme.json"),"$theme.json",Charsets.UTF_8)
        editor.setEditorLanguage(TextMateLanguage.createNoCompletion(grammarSource,themeSource))
        editor.setColorScheme(TextMateColorScheme.create(ThemeRegistry.getInstance()))
    }.onFailure{android.util.Log.w("SlateCodeEditor","Syntax unavailable",it)}
}

@Composable internal fun SlateCodeEditor(root:File,file:File,onClose:()->Unit,onExternal:()->Unit){
    val context=LocalContext.current
    val prefs=remember{context.getSharedPreferences("code_editor",0)}
    val scope=rememberCoroutineScope()
    val dark=MaterialTheme.colorScheme.surface.luminance()<0.5f
    var doc by remember{mutableStateOf<EditorDocument?>(null)}
    var error by remember{mutableStateOf<String?>(null)}
    var loading by remember{mutableStateOf(true)}
    var saving by remember{mutableStateOf(false)}
    var dirty by remember{mutableStateOf(false)}
    var editor by remember{mutableStateOf<CodeEditor?>(null)}
    var generation by remember{mutableIntStateOf(0)}
    var wrap by remember{mutableStateOf(prefs.getBoolean("wrap",false))}
    var numbers by remember{mutableStateOf(prefs.getBoolean("numbers",true))}
    var whitespace by remember{mutableStateOf(prefs.getBoolean("whitespace",false))}
    var font by remember{mutableStateOf(prefs.getFloat("font",14f).coerceIn(9f,30f))}
    var readOnly by remember{mutableStateOf(!file.canWrite())}
    var menu by remember{mutableStateOf(false)}
    var search by remember{mutableStateOf(false)}
    var replace by remember{mutableStateOf(false)}
    var query by remember{mutableStateOf("")}
    var replacement by remember{mutableStateOf("")}
    var matchCase by remember{mutableStateOf(false)}
    var regex by remember{mutableStateOf(false)}
    var jump by remember{mutableStateOf(false)}
    var jumpValue by remember{mutableStateOf("")}
    var pending by remember{mutableStateOf<String?>(null)}
    var line by remember{mutableIntStateOf(1)}
    var column by remember{mutableIntStateOf(1)}
    var lines by remember{mutableIntStateOf(1)}
    var undo by remember{mutableStateOf(false)}
    var redo by remember{mutableStateOf(false)}
    fun reload(){generation++;doc=null;dirty=false;loading=true;error=null;search=false}
    fun leave(action:String){if(saving)return;if(dirty)pending=action else when(action){"reload"->reload();"external"->onExternal();else->onClose()}}
    fun save(after:String?=null){
        val e=editor?:return
        val old=doc?:return
        if(saving||readOnly||!dirty)return
        val value=e.text.toString()
        saving=true;error=null
        scope.launch{
            try{
                doc=withContext(Dispatchers.IO){saveEditorDocument(root,file,old,value)}
                dirty=false
                when(after){"close"->onClose();"reload"->reload();"external"->onExternal()}
            }catch(t:Exception){if(t is CancellationException)throw t;error=t.message?:"Unable to save file"}
            finally{saving=false}
        }
    }
    BackHandler{leave("close")}
    LaunchedEffect(generation){
        try{doc=withContext(Dispatchers.IO){readEditorDocument(file)};error=null}
        catch(t:Exception){if(t is CancellationException)throw t;error=t.message?:"Unable to open file"}
        finally{loading=false}
    }
    LaunchedEffect(wrap,numbers,whitespace,font){
        prefs.edit().putBoolean("wrap",wrap).putBoolean("numbers",numbers).putBoolean("whitespace",whitespace).putFloat("font",font).apply()
    }
    LaunchedEffect(editor,font){editor?.setTextSize(font)}
    LaunchedEffect(editor,search,query,matchCase,regex){
        val e=editor?:return@LaunchedEffect
        e.searcher.stopSearch()
        if(search&&query.isNotEmpty()){
            delay(180)
            runCatching{e.searcher.search(query,EditorSearcher.SearchOptions(!matchCase,regex))}
                .onFailure{error=it.message?:"Invalid search"}
        }
    }
    Column(Modifier.fillMaxSize()){
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
            IconButton(onClick={leave("close")},enabled=!saving){Icon(Icons.Default.ArrowBack,"Back")}
            Column(Modifier.weight(1f)){
                Text(file.name+(if(dirty)" *" else ""),style=MaterialTheme.typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
                Text(doc?.charset?.displayName()?:"Code editor",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick={save()},enabled=dirty&&!readOnly&&!saving){Text("Save")}
            Box{
                IconButton(onClick={menu=true},enabled=!saving){Icon(Icons.Default.MoreVert,"Editor options")}
                DropdownMenu(expanded=menu,onDismissRequest={menu=false}){
                    DropdownMenuItem(text={Text("Go to line")},enabled=editor!=null,onClick={menu=false;jumpValue=line.toString();jump=true})
                    DropdownMenuItem(text={Text("Word wrap")},trailingIcon={Checkbox(wrap,null)},onClick={wrap=!wrap;menu=false})
                    DropdownMenuItem(text={Text("Line numbers")},trailingIcon={Checkbox(numbers,null)},onClick={numbers=!numbers;menu=false})
                    DropdownMenuItem(text={Text("Show whitespace")},trailingIcon={Checkbox(whitespace,null)},onClick={whitespace=!whitespace;menu=false})
                    DropdownMenuItem(text={Text("Read only")},trailingIcon={Checkbox(readOnly,null)},enabled=file.canWrite()&&!dirty,onClick={readOnly=!readOnly;menu=false})
                    DropdownMenuItem(text={Text("Smaller text")},onClick={font=(font-1).coerceAtLeast(9f);menu=false})
                    DropdownMenuItem(text={Text("Larger text")},onClick={font=(font+1).coerceAtMost(30f);menu=false})
                    DropdownMenuItem(text={Text("Reload")},onClick={menu=false;leave("reload")})
                    DropdownMenuItem(text={Text("Open with…")},onClick={menu=false;leave("external")})
                }
            }
        }
        if(loading||saving)LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let{Text(it,Modifier.padding(8.dp),color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)}
        val loaded=doc
        if(loaded!=null){
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceEvenly){
                TextButton(onClick={editor?.undo()},enabled=undo&&!readOnly&&!saving){Text("Undo")}
                TextButton(onClick={editor?.redo()},enabled=redo&&!readOnly&&!saving){Text("Redo")}
                TextButton(onClick={search=!search},enabled=!saving){Text(if(search)"Close search" else "Find")}
                TextButton(onClick={search=true;replace=!replace},enabled=!readOnly&&!saving){Text("Replace")}
            }
            if(search){
                Row(Modifier.fillMaxWidth().padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically){
                    OutlinedTextField(query,{query=it},Modifier.weight(1f),label={Text("Find")},singleLine=true,enabled=!saving)
                    TextButton(onClick={editor?.searcher?.gotoPrevious()},enabled=query.isNotEmpty()){Text("↑")}
                    TextButton(onClick={editor?.searcher?.gotoNext()},enabled=query.isNotEmpty()){Text("↓")}
                }
                Row(Modifier.fillMaxWidth().padding(horizontal=8.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    FilterChip(selected=matchCase,onClick={matchCase=!matchCase},label={Text("Aa")})
                    FilterChip(selected=regex,onClick={regex=!regex},label={Text("Regex")})
                }
                if(replace&&!readOnly)Row(Modifier.fillMaxWidth().padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically){
                    OutlinedTextField(replacement,{replacement=it},Modifier.weight(1f),label={Text("Replace with")},singleLine=true,enabled=!saving)
                    TextButton(onClick={runCatching{editor?.searcher?.replaceCurrentMatch(replacement)}.onFailure{error=it.message}},enabled=query.isNotEmpty()&&!saving){Text("One")}
                    TextButton(onClick={runCatching{editor?.searcher?.replaceAll(replacement)}.onFailure{error=it.message}},enabled=query.isNotEmpty()&&!saving){Text("All")}
                }
            }
            key(generation){
                AndroidView(
                    modifier=Modifier.weight(1f).fillMaxWidth(),
                    factory={ctx->
                        CodeEditor(ctx).apply{
                            setTypefaceText(Typeface.MONOSPACE)
                            setTypefaceLineNumber(Typeface.MONOSPACE)
                            setTextSize(font)
                            installSyntax(this,file,dark)
                            setText(loaded.text)
                            setLineSeparator(when{ "\r\n" in loaded.text->LineSeparator.CRLF; '\r' in loaded.text&&'\n' !in loaded.text->LineSeparator.CR;else->LineSeparator.LF})
                            lines=lineCount
                            subscribeEvent(ContentChangeEvent::class.java){_,_->
                                dirty=true
                                undo=canUndo();redo=canRedo();lines=lineCount
                            }
                            subscribeEvent(SelectionChangeEvent::class.java){_,_->
                                line=cursor.leftLine+1;column=cursor.leftColumn+1
                            }
                            editor=this
                        }
                    },
                    onReset=null,
                    onRelease={it.release();if(editor===it)editor=null},
                    update={e->
                        if(e.isEditable!=(!readOnly&&!saving))e.setEditable(!readOnly&&!saving)
                        e.setWordwrap(wrap)
                        e.setLineNumberEnabled(numbers)
                        e.setNonPrintablePaintingFlags(if(whitespace)CodeEditor.FLAG_DRAW_WHITESPACE_LEADING or CodeEditor.FLAG_DRAW_WHITESPACE_INNER or CodeEditor.FLAG_DRAW_WHITESPACE_TRAILING or CodeEditor.FLAG_DRAW_LINE_SEPARATOR else 0)
                    }
                )
            }
            Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=4.dp),horizontalArrangement=Arrangement.SpaceBetween){
                Text("Ln $line, Col $column",style=MaterialTheme.typography.labelSmall)
                Text("$lines lines"+if(readOnly)" · Read only" else "",style=MaterialTheme.typography.labelSmall)
            }
        }else if(!loading)Row(Modifier.padding(8.dp)){TextButton(onClick={reload()}){Text("Retry")};TextButton(onClick=onExternal){Text("Open with…")}}
    }
    if(jump)AlertDialog(onDismissRequest={jump=false},title={Text("Go to line")},text={OutlinedTextField(jumpValue,{jumpValue=it.filter(Char::isDigit)},singleLine=true,label={Text("1 – $lines")})},confirmButton={TextButton(onClick={editor?.setSelection(((jumpValue.toIntOrNull()?:1)-1).coerceIn(0,(lines-1).coerceAtLeast(0)),0);jump=false}){Text("Go")}},dismissButton={TextButton(onClick={jump=false}){Text("Cancel")}})
    pending?.let{action->
        AlertDialog(onDismissRequest={pending=null},title={Text("Unsaved changes")},text={Text("Save changes before leaving?")},confirmButton={
            TextButton(onClick={pending=null;save(after=action)},enabled=!readOnly){Text("Save")}
        },dismissButton={Row{
            TextButton(onClick={pending=null}){Text("Cancel")}
            TextButton(onClick={pending=null;when(action){"reload"->reload();"external"->{reload();onExternal()};else->onClose()}}){Text("Discard")}
        }})
    }
}
