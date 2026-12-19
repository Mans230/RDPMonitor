package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.data.DemoDocuments
import io.github.mans230.rdpmonitor.feature.more.*
import kotlinx.serialization.json.*
import org.junit.Test
import java.io.File

/**
 * Runs in a temporary copy of the Android unit-test source set. Read the actual
 * Kotlin catalog, with its provider choices and contextual placements, so the
 * portable app never has to interpret Kotlin or fetch a catalog from a server.
 */
class ExportAndroidCatalog {
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @Test fun exportDesktopCatalog() {
        val sections = buildJsonArray {
            for (feature in Feature.entries) add(buildJsonObject {
                put("id", feature.name)
                put("title", feature.title)
                put("description", feature.summary)
                putJsonArray("documents") {
                    for ((name, path) in ToolCatalog.documents(feature)) add(buildJsonObject {
                        put("label", name)
                        put("path", path)
                        put("section", documentSection(feature, path))
                    })
                }
                putJsonArray("tools") {
                    for (tool in ToolCatalog.tools(feature)) add(buildJsonObject {
                        put("section", toolSection(feature, tool))
                        put("title", tool.title)
                        put("effect", tool.effect)
                        put("action", tool.action)
                        put("dangerous", tool.dangerous)
                        putJsonObject("fixed") { tool.fixed.forEach { (key, value) -> put(key, value) } }
                        putJsonArray("fields") {
                            for (field in tool.fields) add(buildJsonObject {
                                put("key", field.key); put("label", field.label)
                                if (field.kind != "text") put("kind", field.kind)
                                if (field.optional) put("optional", true)
                                if (field.options.isNotEmpty()) putJsonArray("options") { field.options.forEach { add(it) } }
                            })
                        }
                    })
                }
            })
        }
        val catalog = buildJsonObject {
            put("features", sections)
            putJsonObject("providers") {
                val providers = ToolCatalog.tools(Feature.Cloud).flatMap { it.fields }
                    .filter { it.key == "provider" }.flatMap { it.options }.distinct()
                for (provider in providers) putJsonArray(provider) { providerOptions(provider).forEach { add(it) } }
            }
            putJsonObject("demo") {
                for (path in Feature.entries.flatMap { ToolCatalog.documents(it) }.map { it.second }.distinct())
                    put(path, DemoDocuments.at(path))
                put("/api/usage", DemoDocuments.at("/api/usage"))
            }
        }
        File("build/AndroidCatalog.json").writeText(
            Json { prettyPrint = true; prettyPrintIndent = "  " }.encodeToString(JsonObject.serializer(), catalog) + "\n"
        )
    }
}
