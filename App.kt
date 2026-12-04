package com.pdftoolkit.ui

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pdftoolkit.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

// ───────── حالة التنفيذ (الواجهة بتعرضها فقط؛ المعالجة كلها في core) ─────────
sealed interface JobState {
    data object Idle : JobState
    data class Running(val done: Int, val total: Int) : JobState
    data class Done(val msg: String) : JobState
    data class Failed(val msg: String) : JobState
}

class JobVm(app: Application) : AndroidViewModel(app) {
    private val _s = MutableStateFlow<JobState>(JobState.Idle)
    val state = _s.asStateFlow()
    private var job: Job? = null

    /** cleanup: ملف الإخراج اللي يتمسح لو العملية فشلت/اتلغت (علشان ما يفضلش ملف ناقص). */
    fun start(cleanup: Uri?, block: suspend (Progress) -> String) {
        job = viewModelScope.launch {
            _s.value = JobState.Running(0, 1)
            _s.value = try {
                JobState.Done(block { d, t -> _s.value = JobState.Running(d, t) })
            } catch (e: CancellationException) {
                fail(cleanup, "تم الإلغاء")
            } catch (e: OutOfMemoryError) {
                fail(cleanup, "الذاكرة لا تكفي لهذا الملف")
            } catch (e: Exception) {
                fail(cleanup, e.message ?: e.toString())
            }
            Storage.cleanTemp(getApplication())            // تنظيف الملفات المؤقتة في كل الحالات
        }
    }

    private fun fail(cleanup: Uri?, msg: String): JobState {
        cleanup?.let { runCatching { DocumentsContract.deleteDocument(getApplication<Application>().contentResolver, it) } }
        return JobState.Failed(msg)
    }

    fun cancel() { job?.cancel() }
    fun reset() { if (_s.value !is JobState.Running) _s.value = JobState.Idle }
}

private val PDF = arrayOf("application/pdf")
private val IMG = arrayOf("image/*")

/** outMime = null يعني الإخراج مجلد (عدة ملفات). */
enum class Tool(
    val title: String, val icon: String, val inMime: Array<String>,
    val multi: Boolean, val outMime: String?, val outName: String,
) {
    COMPRESS_PDF("ضغط PDF", "🗜️", PDF, false, "application/pdf", "compressed.pdf"),
    MERGE_PDF("دمج PDF", "➕", PDF, true, "application/pdf", "merged.pdf"),
    NUMBER_PDF("ترقيم الصفحات", "🔢", PDF, false, "application/pdf", "numbered.pdf"),
    LOCK_PDF("قفل PDF بكلمة سر", "🔒", PDF, false, "application/pdf", "locked.pdf"),
    IMAGES_TO_PDF("صور إلى PDF", "🖼️", IMG, true, "application/pdf", "images.pdf"),
    PDF_TO_IMAGES("PDF إلى صور JPG", "📷", PDF, false, null, ""),
    COMPRESS_IMG("ضغط الصور", "📉", IMG, true, null, ""),
    RESIZE_IMG("تغيير حجم الصورة", "📐", IMG, false, "image/jpeg", "resized.jpg"),
}

@Composable
fun App(vm: JobVm = viewModel()) {
    var tool by remember { mutableStateOf<Tool?>(null) }
    val t = tool
    if (t == null) Home { tool = it }
    else {
        BackHandler { if (vm.state.value !is JobState.Running) { vm.reset(); tool = null } }
        ToolScreen(t, vm) { vm.reset(); tool = null }
    }
}

@Composable
fun Home(onPick: (Tool) -> Unit) {
    Column(Modifier.padding(16.dp)) {
        Text("أدوات PDF والصور", style = MaterialTheme.typography.headlineSmall)
        Text("بدون إنترنت — ملفاتك لا تغادر جهازك", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(16.dp))
        LazyVerticalGrid(
            GridCells.Fixed(2),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(Tool.entries) { t ->
                Card(Modifier.fillMaxWidth().height(110.dp).clickable { onPick(t) }) {
                    Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
                        Text(t.icon, fontSize = 32.sp)
                        Text(t.title)
                    }
                }
            }
        }
    }
}

@Composable
fun ToolScreen(tool: Tool, vm: JobVm, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val st by vm.state.collectAsState()
    val running = st is JobState.Running
    var inputs by remember { mutableStateOf(emptyList<Uri>()) }
    var level by remember { mutableIntStateOf(1) }
    var pw by remember { mutableStateOf("") }
    var start by remember { mutableStateOf("1") }
    var from by remember { mutableStateOf("1") }
    var to by remember { mutableStateOf("") }
    var size by remember { mutableFloatStateOf(14f) }
    var hPos by remember { mutableIntStateOf(1) }
    var vPos by remember { mutableIntStateOf(1) }
    var byPct by remember { mutableStateOf(false) }
    var wTxt by remember { mutableStateOf("") }
    var hTxt by remember { mutableStateOf("") }
    var keep by remember { mutableStateOf(true) }
    var pct by remember { mutableStateOf("50") }

    // نلتقط القيم الحالية قبل بدء المهمة (المستخدم ممكن يعدّل الحقول أثناء التنفيذ)
    fun go(out: Uri) {
        val ins = inputs; val lv = level; val pass = pw
        val nopts = NumberOpts(
            start = start.toIntOrNull() ?: 1,
            from = (from.toIntOrNull() ?: 1).coerceAtLeast(1),
            to = to.toIntOrNull() ?: Int.MAX_VALUE,
            size = size,
            h = listOf(HPos.RIGHT, HPos.CENTER, HPos.LEFT)[hPos],
            v = if (vPos == 0) VPos.TOP else VPos.BOTTOM,
        )
        val spec: ImageTools.Spec =
            if (byPct) ImageTools.Spec.Pct((pct.toIntOrNull() ?: 100).coerceAtLeast(1))
            else ImageTools.Spec.Px(wTxt.toIntOrNull(), hTxt.toIntOrNull(), keep)
        vm.start(if (tool.outMime != null) out else null) { p ->
            when (tool) {
                Tool.COMPRESS_PDF -> PdfCompressor.execute(ctx, ins[0], out, PdfCompressor.Level.entries[lv], p)
                Tool.MERGE_PDF -> PdfMerger.execute(ctx, ins, out, p)
                Tool.NUMBER_PDF -> PdfNumberer.execute(ctx, ins[0], out, nopts, p)
                Tool.LOCK_PDF -> PdfLocker.execute(ctx, ins[0], out, pass, p)
                Tool.IMAGES_TO_PDF -> ImagesToPdf.execute(ctx, ins, out, p)
                Tool.PDF_TO_IMAGES -> PdfToImages.execute(ctx, ins[0], out, intArrayOf(100, 150, 220)[lv], intArrayOf(60, 80, 92)[lv], p)
                Tool.COMPRESS_IMG -> ImageTools.compress(ctx, ins, out, ImageTools.Preset.entries[lv], p)
                Tool.RESIZE_IMG -> ImageTools.resize(ctx, ins[0], out, spec)
            }
        }
    }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { r ->
        if (r.isNotEmpty()) inputs = if (tool.multi) inputs + r else r.take(1)
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(tool.outMime ?: "*/*")) { if (it != null) go(it) }
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { if (it != null) go(it) }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack, enabled = !running) { Text("رجوع") }
            Text("${tool.icon} ${tool.title}", style = MaterialTheme.typography.titleLarge)
        }

        Button(onClick = { pick.launch(tool.inMime) }, enabled = !running) {
            Text(if (tool.multi) "اختيار الملفات" else "اختيار الملف")
        }
        val names = remember(inputs) { inputs.map { Storage.name(ctx, it) } }
        names.forEachIndexed { i, n ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${i + 1}. $n", Modifier.weight(1f), maxLines = 1)
                if (tool.multi) {   // ترتيب الدمج بإيد المستخدم
                    TextButton({ if (i > 0) inputs = inputs.swap(i, i - 1) }) { Text("▲") }
                    TextButton({ if (i < inputs.lastIndex) inputs = inputs.swap(i, i + 1) }) { Text("▼") }
                    TextButton({ inputs = inputs.filterIndexed { j, _ -> j != i } }) { Text("✕") }
                }
            }
        }

        if (tool == Tool.COMPRESS_PDF || tool == Tool.COMPRESS_IMG || tool == Tool.PDF_TO_IMAGES) {
            Text("مستوى الجودة")
            Choice(listOf("أصغر حجم", "متوازن", "أعلى جودة"), level) { level = it }
            Text(
                listOf("أصغر حجم مع انخفاض في الجودة", "توازن بين الحجم والجودة", "جودة عالية مع حجم أقل من الأصل")[level],
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (tool == Tool.LOCK_PDF) {
            OutlinedTextField(pw, { pw = it }, label = { Text("كلمة السر") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
        }
        if (tool == Tool.NUMBER_PDF) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Num(start, "يبدأ من", Modifier.weight(1f)) { start = it }
                Num(from, "من صفحة", Modifier.weight(1f)) { from = it }
                Num(to, "إلى صفحة", Modifier.weight(1f)) { to = it }
            }
            Text("حجم الرقم: ${size.toInt()}")
            Slider(size, { size = it }, valueRange = 8f..48f)
            Text("الموضع أفقيًا"); Choice(listOf("يمين", "وسط", "يسار"), hPos) { hPos = it }
            Text("الموضع رأسيًا"); Choice(listOf("أعلى", "أسفل"), vPos) { vPos = it }
        }
        if (tool == Tool.RESIZE_IMG) {
            Choice(listOf("بالبكسل", "بالنسبة %"), if (byPct) 1 else 0) { byPct = it == 1 }
            if (byPct) Num(pct, "النسبة % من الأصل") { pct = it }
            else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Num(wTxt, "العرض px", Modifier.weight(1f)) { wTxt = it }
                    Num(hTxt, "الطول px", Modifier.weight(1f)) { hTxt = it }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(keep, { keep = it }); Text("  قفل التناسب بين الطول والعرض")
                }
            }
        }

        Button(
            onClick = { if (tool.outMime != null) save.launch(tool.outName) else tree.launch(null) },
            enabled = inputs.isNotEmpty() && !running,
        ) { Text("ابدأ") }

        when (val s = st) {
            is JobState.Running -> {
                LinearProgressIndicator(progress = { s.done / maxOf(1, s.total).toFloat() }, modifier = Modifier.fillMaxWidth())
                Text("${s.done} من ${s.total}")
                OutlinedButton(onClick = { vm.cancel() }) { Text("إلغاء") }
            }
            is JobState.Done -> Text("تم: ${s.msg}")
            is JobState.Failed -> Text(s.msg, color = MaterialTheme.colorScheme.error)
            JobState.Idle -> {}
        }
    }
}

@Composable
fun Choice(opts: List<String>, sel: Int, onSel: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        opts.forEachIndexed { i, t -> FilterChip(selected = i == sel, onClick = { onSel(i) }, label = { Text(t) }) }
    }
}

@Composable
fun Num(v: String, label: String, modifier: Modifier = Modifier, onChange: (String) -> Unit) =
    OutlinedTextField(
        v, { onChange(it.filter(Char::isDigit)) }, modifier, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )

private fun <T> List<T>.swap(i: Int, j: Int) = toMutableList().also { val t = it[i]; it[i] = it[j]; it[j] = t }
