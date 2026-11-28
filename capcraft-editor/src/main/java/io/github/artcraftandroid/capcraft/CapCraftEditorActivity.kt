package io.github.artcraftandroid.capcraft

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.lifecycleScope
import io.github.artcraftandroid.capcraft.core.createProject
import io.github.artcraftandroid.capcraft.ui.CapCraftTheme
import io.github.artcraftandroid.capcraft.ui.editor.EditorScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The single entry point the host app uses to open CapCraft's editor.
 * It creates an engine project, lets the host rebuild that project from its
 * own draft, then shows CapCraft's editor unchanged.
 */
class CapCraftEditorActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val draftJson = intent.getStringExtra(EXTRA_DRAFT_JSON).orEmpty()
        val draftId = intent.getStringExtra(EXTRA_DRAFT_ID).orEmpty()
        val existingProject = intent.getStringExtra(EXTRA_PROJECT_PATH).orEmpty()

        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                CapCraftEngine.ensure(this@CapCraftEditorActivity)
                val project = if (existingProject.isNotEmpty() &&
                    java.io.File(existingProject, "concat.json").exists()
                ) {
                    existingProject
                } else {
                    createProject("Edit by Alex draft", 1080u, 1920u, 30u).path
                }
                CapCraftBridge.host?.applyDraft(project, draftJson)
                project
            }.onFailure { it.printStackTrace() }.getOrNull()?.let { project ->
                withContext(Dispatchers.Main) { readyProject = project }
            }
        }

        setContent {
            CapCraftTheme {
                val project = readyProject
                if (project == null) {
                    Box(Modifier.fillMaxSize().background(Color.Black), Alignment.Center) {
                        CircularProgressIndicator(color = Color(0xFF00CAE0))
                    }
                } else {
                    EditorScreen(
                        path = project,
                        incoming = emptyList(),
                        then = null,
                        close = {
                            CapCraftBridge.host?.onClosed()
                            setResult(Activity.RESULT_OK)
                            finish()
                        },
                    )
                    io.github.artcraftandroid.capcraft.ui.common.MediaPickerHost()
                }
            }
        }
    }

    private var readyProject: String? by mutableStateOf<String?>(null)

    companion object {
        const val EXTRA_DRAFT_JSON = "capcraft_draft_json"
        const val EXTRA_DRAFT_ID = "capcraft_draft_id"
        const val EXTRA_PROJECT_PATH = "capcraft_project_path"

        fun launch(context: Context, draftJson: String, draftId: String, projectPath: String = "") {
            val intent = Intent(context, CapCraftEditorActivity::class.java).apply {
                putExtra(EXTRA_DRAFT_JSON, draftJson)
                putExtra(EXTRA_DRAFT_ID, draftId)
                putExtra(EXTRA_PROJECT_PATH, projectPath)
                // Launched from a viewmodel with the application context.
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
