package com.alex.photoeditor.core.templates

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Loads the curated templates bundled in assets/templates. */
object TemplateCatalog {
    private val json = Json { ignoreUnknownKeys = true }
    private const val DIR = "templates"

    /**
     * Both formats are accepted: a low-level [TemplateSpec] (`tracks`) and a
     * reusable [TemplateRecipe] (`blocks`), which is compiled on load. Old
     * hand-authored specs keep working; new templates should be recipes.
     */
    fun load(context: Context): List<TemplateSpec> =
        context.assets.list(DIR).orEmpty()
            .filter { it.endsWith(".json") }
            .mapNotNull { name ->
                runCatching {
                    val text = context.assets.open("$DIR/$name").bufferedReader().use { it.readText() }
                    val root = json.parseToJsonElement(text) as? JsonObject
                    if (root?.containsKey("blocks") == true) {
                        RecipeCompiler.compile(json.decodeFromString<TemplateRecipe>(text))
                    } else {
                        json.decodeFromString<TemplateSpec>(text)
                    }
                }.getOrNull()
            }
            .sortedBy { it.name }
}
