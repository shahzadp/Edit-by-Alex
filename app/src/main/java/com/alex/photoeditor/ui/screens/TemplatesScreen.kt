package com.alex.photoeditor.ui.screens

import android.net.Uri
import android.widget.VideoView
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.compose.ui.viewinterop.AndroidView
import com.alex.photoeditor.core.VideoStore
import com.alex.photoeditor.core.templates.TemplateCatalog
import com.alex.photoeditor.core.templates.TemplateSpec
import com.alex.photoeditor.engine.CapCraftEditorBridge
import com.alex.photoeditor.engine.TemplateBuilder
import com.alex.photoeditor.engine.TemplatePreviewRenderer
import io.github.artcraftandroid.capcraft.CapCraftEditorActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Templates: engine-rendered 9:16 thumbnails, then a live preview tab. */
@Composable
fun TemplatesScreen(vm: com.alex.photoeditor.ui.EditorViewModel, onUse: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val templates = remember { mutableStateOf<List<TemplateSpec>>(emptyList()) }
    val thumbs = remember { mutableStateOf<Map<String, ImageBitmap>>(emptyMap()) }
    val busy = remember { mutableStateOf(false) }
    val message = remember { mutableStateOf<String?>(null) }
    val pending = remember { mutableStateOf<TemplateSpec?>(null) }
    val collected = remember { mutableStateListOf<Uri>() }
    val needed = remember { mutableStateOf(0) }
    val relaunchPicker = remember { mutableStateOf<(() -> Unit)?>(null) }

    LaunchedEffect(Unit) {
        templates.value = withContext(Dispatchers.IO) { TemplateCatalog.load(context) }
    }

    // One composited engine frame per template, on a background thread.
    LaunchedEffect(templates.value) {
        val all = templates.value
        // Bundled covers decode instantly; put those up first.
        val instant = HashMap<String, ImageBitmap>()
        all.filter { it.thumbAsset != null }.forEach { template ->
            runCatching {
                context.assets.open("templates/${template.thumbAsset}").use { stream ->
                    android.graphics.BitmapFactory.decodeStream(stream)?.asImageBitmap()
                }
            }.getOrNull()?.let { instant[template.id] = it }
        }
        thumbs.value = instant.toMap()

        // Engine-rendered covers are the slow ones. Cache them to disk and
        // render them concurrently instead of one after another.
        val rendered = all.filter { it.thumbAsset == null }
        coroutineScope {
            val pending = rendered.map { template ->
                async(Dispatchers.IO) {
                    val cache = java.io.File(context.cacheDir, "template_thumb_${template.id}.png")
                    val cached = if (cache.exists()) {
                        runCatching {
                            android.graphics.BitmapFactory.decodeFile(cache.absolutePath)
                                ?.asImageBitmap()
                        }.getOrNull()
                    } else null
                    val bitmap = cached ?: runCatching {
                        TemplatePreviewRenderer.frame(context, template, 500_000L, 180, 320)
                    }.getOrNull()?.let { frame ->
                        runCatching {
                            java.io.FileOutputStream(cache).use { out ->
                                frame.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, out)
                            }
                        }
                        frame.asImageBitmap()
                    }
                    template.id to bitmap
                }
            }
            pending.forEach { deferred ->
                val (id, bitmap) = deferred.await()
                if (bitmap != null) thumbs.value = thumbs.value + (id to bitmap)
            }
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris: List<Uri> ->
        val template = pending.value ?: return@rememberLauncherForActivityResult
        if (uris.isNotEmpty()) collected.addAll(uris)

        // Keep the picker open until every placeholder has media, so choosing
        // one clip for a three-clip template is a step, not an error.
        if (collected.size < needed.value && uris.isNotEmpty()) {
            relaunchPicker.value?.invoke()
            return@rememberLauncherForActivityResult
        }
        if (collected.isEmpty()) return@rememberLauncherForActivityResult

        busy.value = true
        scope.launch {
            val result = runCatching {
                val substitutions = withContext(Dispatchers.IO) {
                    val placeholders = template.materials.filter { it.placeholder }
                    val paths = collected.take(needed.value).map { uri ->
                        VideoStore.import(context, uri).absolutePath
                    }
                    placeholders.mapIndexed { index, material ->
                        material.id to paths[index % paths.size]
                    }.toMap()
                }
                TemplateBuilder.build(context, template, substitutions)
            }
            busy.value = false
            result.onSuccess { draft ->
                CapCraftEditorBridge.attach(context)
                CapCraftEditorActivity.launch(
                    context,
                    draft,
                    "",
                    CapCraftEditorBridge.projectPathFor(draft),
                )
                onUse()
            }.onFailure { failure ->
                message.value = "Could not use template: ${failure.message}"
            }
        }
    }

    relaunchPicker.value = { picker.launch(arrayOf("video/*", "image/*")) }

    fun use(template: TemplateSpec) {
        pending.value = template
        collected.clear()
        needed.value = template.materials.count { it.placeholder }
        picker.launch(arrayOf("video/*", "image/*"))
    }

    val feedIds = templates.value.map { it.id }
    if (vm.selectedTemplateId in feedIds) {
        TemplateFeed(
            templates = templates.value,
            startId = vm.selectedTemplateId,
            thumbs = thumbs.value,
            busy = busy.value,
            message = message.value,
            onUse = { use(it) },
            onCurrent = { vm.openTemplatePreview(it) },
        )
        return
    }

    Column(Modifier.fillMaxSize().background(Color(0xFF101014)).padding(16.dp)) {
        Text(
            "Templates",
            color = Color.White,
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
        )
        message.value?.let { Text(it, color = Color(0xFFFF8080)) }
        if (busy.value) CircularProgressIndicator(color = Color(0xFF00CAE0))

        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = Modifier.fillMaxSize().padding(top = 12.dp),
        ) {
            gridItems(templates.value, key = { it.id }) { template ->
                Card(
                    Modifier
                        .padding(4.dp)
                        .clickable { vm.openTemplatePreview(template.id) },
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .aspectRatio(9f / 16f)
                            .background(Color(0xFF242428))
                            .clickable { vm.openTemplatePreview(template.id) },
                    ) {
                        thumbs.value[template.id]?.let { bitmap ->
                            Image(
                                bitmap,
                                contentDescription = template.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        Box(
                            Modifier
                                .align(Alignment.BottomEnd)
                                .padding(6.dp)
                                .zIndex(1f)
                                .background(
                                    Color(0x80000000),
                                    androidx.compose.foundation.shape.RoundedCornerShape(4.dp),
                                )
                                .padding(horizontal = 5.dp, vertical = 2.dp),
                        ) {
                            Text(
                                "${template.materials.count { it.placeholder }}",
                                color = Color.White,
                                fontSize = 10.sp,
                            )
                        }
                        Box(
                            Modifier
                                .align(Alignment.BottomStart)
                                .fillMaxWidth()
                                .background(Color(0x99000000))
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        ) {
                            Text(template.name, color = Color.White, fontSize = 13.sp, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

/** The cover stays visible until the video has decoded its first frame. */
@Composable
private fun TemplateVideo(file: java.io.File) {
    val ready = remember { mutableStateOf(false) }
    AndroidView(
        factory = { ctx ->
            VideoView(ctx).apply {
                setVideoPath(file.absolutePath)
                setOnPreparedListener { player ->
                    player.isLooping = true
                    player.setVolume(1f, 1f)
                    player.start()
                    ready.value = true
                }
            }
        },
        modifier = Modifier
            .fillMaxSize()
            .alpha(if (ready.value) 1f else 0f),
        onRelease = { view -> view.stopPlayback() },
    )
}

/**
 * A vertically snapping feed of every template. Swiping changes the current
 * template and keeps the viewmodel in step, so "Use template" always acts on
 * whatever is on screen.
 */
@Composable
private fun TemplateFeed(
    templates: List<TemplateSpec>,
    startId: String?,
    thumbs: Map<String, ImageBitmap>,
    busy: Boolean,
    message: String?,
    onUse: (TemplateSpec) -> Unit,
    onCurrent: (String) -> Unit,
) {
    val context = LocalContext.current
    val state = rememberLazyListState()
    val initial = templates.indexOfFirst { it.id == startId }.coerceAtLeast(0)
    LaunchedEffect(Unit) { state.scrollToItem(initial) }

    val activeIndex = state.firstVisibleItemIndex
    val active = templates.getOrNull(activeIndex)
    LaunchedEffect(active?.id) { active?.let { onCurrent(it.id) } }

    // Only the visible page without a bundled preview needs engine frames.
    val frame = remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(active?.id) {
        val template = active ?: return@LaunchedEffect
        frame.value = null
        if (template.previewAsset != null) return@LaunchedEffect
        val player = android.media.MediaPlayer().apply {
            setDataSource(TemplatePreviewRenderer.sampleFile(context).absolutePath)
            isLooping = true
            setVolume(1f, 1f)
            prepare()
            start()
        }
        try {
            while (isActive) {
                val at = player.currentPosition.toLong() * 1_000L
                val bitmap = TemplatePreviewRenderer.frame(context, template, at, 360, 640)
                if (bitmap != null) frame.value = bitmap.asImageBitmap()
                delay(33L)
            }
        } finally {
            runCatching { player.stop() }
            player.release()
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(Color.Black),
        state = state,
        flingBehavior = rememberSnapFlingBehavior(state),
    ) {
        items(templates.size) { index ->
            val template = templates[index]
            val isActive = index == activeIndex
            val preview = if (isActive) template.previewAsset?.let { asset ->
                val file = java.io.File(context.cacheDir, "official_${asset}")
                if (!file.exists()) {
                    context.assets.open("templates/$asset").use { input ->
                        java.io.FileOutputStream(file).use { output -> input.copyTo(output) }
                    }
                }
                file
            } else null

            Box(Modifier.fillParentMaxSize().background(Color(0xFF101014))) {
                // A cover is always drawn first: a pager page must never be
                // blank while its video is being prepared.
                thumbs[template.id]?.let { bitmap ->
                    Image(
                        bitmap,
                        contentDescription = template.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                when {
                    preview != null -> TemplateVideo(preview)
                    isActive && template.previewAsset == null -> frame.value?.let { bitmap ->
                        Image(
                            bitmap,
                            contentDescription = "Template preview",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .background(Color(0x99000000))
                        .padding(horizontal = 16.dp, vertical = 20.dp),
                ) {
                    Column {
                        Text(
                            template.name,
                            color = Color.White,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(8.dp))
                        message?.let { Text(it, color = Color(0xFFFF8080)) }
                        if (busy) CircularProgressIndicator(color = Color(0xFF00CAE0))
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = { onUse(template) }) {
                            Text("use")
                        }
                    }
                }

                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(16.dp)
                        .background(
                            Color(0x80000000),
                            androidx.compose.foundation.shape.RoundedCornerShape(4.dp),
                        )
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                ) {
                    Text(
                        "${template.materials.count { it.placeholder }}",
                        color = Color.White,
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }
}
