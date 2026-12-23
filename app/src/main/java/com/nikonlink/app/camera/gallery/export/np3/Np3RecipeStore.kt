package com.nikonlink.app.camera.gallery.export.np3

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.nikonlink.app.camera.gallery.export.CubeLut
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 云创配方库（第 2 档）：本地保存导入的 .NP3 原始字节与元数据，不上传、不写相机。
 *
 * 存放位置 `filesDir/np3-recipes/`：
 * - `index.json`：配方元数据列表（含 sha256，用于去重）；
 * - `<id>.np3`：原始 NP3 文件，逐字节保留；
 *
 * 与现有 `filesDir/luts/active.cube`（用户自备 .cube）互不覆盖，由 ShareActivity 决定当前用哪套。
 */
@Singleton
class Np3RecipeStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    data class StoredRecipe(
        val id: String,
        val name: String,
        val fileName: String,
        val comment: String?,
        val summary: String,
        val sha256: String,
        val favorite: Boolean = false,
        val importedAt: Long = System.currentTimeMillis()
    )

    sealed interface ImportOutcome {
        data class Added(val recipe: StoredRecipe) : ImportOutcome
        data class Duplicate(val fileName: String) : ImportOutcome
        data class Invalid(val fileName: String, val reason: String) : ImportOutcome
    }

    private val gson = Gson()
    private val dir: File get() = File(context.filesDir, "np3-recipes").apply { mkdirs() }
    private val indexFile: File get() = File(dir, "index.json")
    private val lutCache = HashMap<String, CubeLut>()

    fun list(query: String = "", favoritesOnly: Boolean = false): List<StoredRecipe> {
        val all = readIndex()
        val q = query.trim()
        return all.filter { item ->
            (!favoritesOnly || item.favorite) &&
                (q.isEmpty() || item.name.contains(q, true) ||
                    item.fileName.contains(q, true) || item.comment.orEmpty().contains(q, true))
        }.sortedWith(compareByDescending<StoredRecipe> { it.favorite }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    fun get(id: String): StoredRecipe? = readIndex().firstOrNull { it.id == id }

    fun getBytes(id: String): ByteArray? = File(dir, "$id.np3").takeIf { it.isFile }?.readBytes()

    fun getRecipe(id: String): Np3Recipe? = getBytes(id)?.let { Np3Parser.parse(it) }

    /** 把配方转成 CubeLut 并缓存；解析失败返回 null（调用方回退到不加 LUT）。 */
    fun getCubeLut(id: String): CubeLut? {
        lutCache[id]?.let { return it }
        val recipe = getRecipe(id) ?: return null
        val lut = runCatching { CubeLut.parse(Np3ToCube.toCubeText(recipe)) }
            .onFailure { Timber.tag(TAG).w(it, "NP3 -> LUT failed: $id") }
            .getOrNull()
        if (lut != null) lutCache[id] = lut
        return lut
    }

    suspend fun importFiles(items: List<Pair<String, ByteArray>>): List<ImportOutcome> =
        withContext(Dispatchers.IO) {
            val outcomes = mutableListOf<ImportOutcome>()
            val index = readIndex().toMutableList()
            items.forEach { (fileName, bytes) ->
                val outcome = importOne(fileName, bytes, index)
                outcomes.add(outcome)
            }
            writeIndex(index)
            outcomes
        }

    /** 导入 .zip 包内所有 .NP3（限制条目数与解压大小，避免恶意压缩包）。 */
    suspend fun importZip(fileName: String, bytes: ByteArray): List<ImportOutcome> =
        withContext(Dispatchers.IO) {
            val outcomes = mutableListOf<ImportOutcome>()
            val index = readIndex().toMutableList()
            val entryLimit = 200
            val totalLimit = 16L * 1024 * 1024
            var total = 0L
            runCatching {
                ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                    var entry = zip.nextEntry
                    var count = 0
                    while (entry != null && count < entryLimit) {
                        if (!entry.isDirectory && entry.name.endsWith(".np3", ignoreCase = true)) {
                            val buf = zip.readBytes()
                            total += buf.size
                            if (total > totalLimit) {
                                outcomes.add(ImportOutcome.Invalid(fileName, "压缩包内容过大"))
                                break
                            }
                            outcomes.add(importOne(entry.name.substringAfterLast('/'), buf, index))
                            count++
                        }
                        entry = zip.nextEntry
                    }
                }
            }.onFailure {
                outcomes.add(ImportOutcome.Invalid(fileName, "无法解压：${it.message ?: "格式错误"}"))
            }
            writeIndex(index)
            outcomes
        }

    private fun importOne(
        fileName: String,
        bytes: ByteArray,
        index: MutableList<StoredRecipe>
    ): ImportOutcome {
        val cleanName = fileName.substringAfterLast('/').substringAfterLast('\\')
        if (bytes.size > 256 * 1024) {
            return ImportOutcome.Invalid(cleanName, "文件超过 256KB")
        }
        val recipe = Np3Parser.parse(bytes)
            ?: return ImportOutcome.Invalid(cleanName, "不是有效的 .NP3 配方")
        val hash = sha256(bytes)
        if (index.any { it.sha256 == hash }) {
            return ImportOutcome.Duplicate(cleanName)
        }
        val id = "np3_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val file = File(dir, "$id.np3")
        runCatching { file.writeBytes(bytes) }
            .onFailure { return ImportOutcome.Invalid(cleanName, "写入失败") }
        val stored = StoredRecipe(
            id = id,
            name = recipe.name,
            fileName = cleanName,
            comment = recipe.comment,
            summary = recipe.summary(),
            sha256 = hash
        )
        index.add(stored)
        return ImportOutcome.Added(stored)
    }

    fun toggleFavorite(id: String): StoredRecipe? {
        val index = readIndex().toMutableList()
        val pos = index.indexOfFirst { it.id == id }
        if (pos < 0) return null
        val updated = index[pos].copy(favorite = !index[pos].favorite)
        index[pos] = updated
        writeIndex(index)
        return updated
    }

    fun delete(id: String) {
        val index = readIndex().toMutableList()
        if (index.removeAll { it.id == id }) {
            writeIndex(index)
            File(dir, "$id.np3").delete()
            lutCache.remove(id)
        }
    }

    fun count(): Int = readIndex().size

    private fun readIndex(): List<StoredRecipe> {
        val f = indexFile
        if (!f.isFile) return emptyList()
        return runCatching {
            val type = object : TypeToken<List<StoredRecipe>>() {}.type
            gson.fromJson<List<StoredRecipe>>(f.readText(), type) ?: emptyList()
        }.onFailure { Timber.tag(TAG).w(it, "Read NP3 index failed") }
            .getOrDefault(emptyList())
    }

    private fun writeIndex(list: List<StoredRecipe>) {
        runCatching { indexFile.writeText(gson.toJson(list)) }
            .onFailure { Timber.tag(TAG).w(it, "Write NP3 index failed") }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val TAG = "Np3RecipeStore"
    }
}
