package com.nikonlink.app.camera.gallery.export.np3

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.nikonlink.app.R
import com.nikonlink.app.databinding.ActivityRecipeLibraryBinding
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.ui.NlFeedback
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 云创配方库页面：导入 / 收藏 / 搜索 / 删除 .NP3，选择当前试色配方。 */
@AndroidEntryPoint
class RecipeLibraryActivity : AppCompatActivity() {

    @Inject
    lateinit var store: Np3RecipeStore

    @Inject
    lateinit var settings: AppSettings

    private lateinit var binding: ActivityRecipeLibraryBinding
    private var favoritesOnly = false

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            val np3Items = mutableListOf<Pair<String, ByteArray>>()
            val zipItems = mutableListOf<Pair<String, ByteArray>>()
            uris.forEach { uri ->
                val name = uri.lastPathSegment?.substringAfterLast('/') ?: "unknown"
                val bytes = runCatching {
                    contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }.getOrNull()
                if (bytes == null || bytes.isEmpty()) {
                    NlFeedback.show(this@RecipeLibraryActivity, "读取失败：$name")
                    return@forEach
                }
                if (name.endsWith(".zip", ignoreCase = true)) zipItems.add(name to bytes)
                else np3Items.add(name to bytes)
            }
            val outcomes = mutableListOf<Np3RecipeStore.ImportOutcome>()
            if (np3Items.isNotEmpty()) outcomes.addAll(store.importFiles(np3Items))
            zipItems.forEach { (name, bytes) -> outcomes.addAll(store.importZip(name, bytes)) }

            val added = outcomes.filterIsInstance<Np3RecipeStore.ImportOutcome.Added>().size
            val dup = outcomes.filterIsInstance<Np3RecipeStore.ImportOutcome.Duplicate>().size
            val invalid = outcomes.filterIsInstance<Np3RecipeStore.ImportOutcome.Invalid>()
            val msg = buildString {
                append("已导入 $added 个配方")
                if (dup > 0) append(" · 跳过重复 $dup 个")
                if (invalid.isNotEmpty()) append(" · 失败 ${invalid.size} 个（${invalid.first().reason}）")
            }
            NlFeedback.show(this@RecipeLibraryActivity, msg)
            render()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRecipeLibraryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnClose.setOnClickListener { finish() }
        binding.btnImport.setOnClickListener {
            runCatching { importLauncher.launch(arrayOf("*/*")) }
                .onFailure { NlFeedback.show(this, "没有可用的文件选择器") }
        }
        binding.chipFavorites.setOnClickListener {
            favoritesOnly = !favoritesOnly
            updateFilterUi()
            render()
        }
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = render()
        })
        updateFilterUi()
        render()
    }

    private fun updateFilterUi() {
        binding.chipFavorites.setBackgroundResource(
            if (favoritesOnly) R.drawable.bg_chip_selected else R.drawable.bg_chip
        )
        binding.chipFavorites.setTextColor(
            ContextCompat.getColor(this, if (favoritesOnly) R.color.on_primary else R.color.text_primary)
        )
    }

    private fun render() {
        val activeId = settings.activeNp3RecipeId
        val items = store.list(binding.etSearch.text?.toString().orEmpty(), favoritesOnly)
        binding.tvSubtitle.text = "共 ${store.count()} 个配方 · 仅本机试色，不写入相机"
        binding.tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        binding.recipeList.removeAllViews()
        items.forEach { item -> binding.recipeList.addView(buildRow(item, activeId == item.id)) }
    }

    private fun buildRow(item: Np3RecipeStore.StoredRecipe, isActive: Boolean): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val title = TextView(this).apply {
            text = buildString {
                append(item.name)
                if (isActive) append("   · 当前")
            }
            setTextColor(ContextCompat.getColor(this@RecipeLibraryActivity, R.color.text_primary))
            textSize = 15f
            setTypeface(null, if (isActive) Typeface.BOLD else Typeface.NORMAL)
        }
        card.addView(title)
        card.addView(TextView(this).apply {
            text = item.summary
            setTextColor(ContextCompat.getColor(this@RecipeLibraryActivity, R.color.text_secondary))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        })
        item.comment?.takeIf { it.isNotBlank() }?.let { comment ->
            card.addView(TextView(this).apply {
                text = comment
                setTextColor(ContextCompat.getColor(this@RecipeLibraryActivity, R.color.text_tertiary))
                textSize = 11f
                maxLines = 2
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            })
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val fav = TextView(this).apply {
            text = if (item.favorite) "★ 已收藏" else "☆ 收藏"
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@RecipeLibraryActivity, R.color.text_secondary))
            setBackgroundResource(R.drawable.bg_chip)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                store.toggleFavorite(item.id)
                render()
            }
        }
        val choose = TextView(this).apply {
            text = if (isActive) "取消使用" else "用这个试色"
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@RecipeLibraryActivity,
                if (isActive) R.color.text_primary else R.color.on_primary))
            setBackgroundResource(if (isActive) R.drawable.bg_chip else R.drawable.bg_chip_selected)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
            setOnClickListener {
                settings.activeNp3RecipeId = if (isActive) null else item.id
                NlFeedback.show(this@RecipeLibraryActivity,
                    if (isActive) "已取消试色配方" else "已选：${item.name}，分享页生效")
                render()
            }
        }
        val del = TextView(this).apply {
            text = "删除"
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@RecipeLibraryActivity, R.color.text_tertiary))
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(4), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(4) }
            setOnClickListener {
                store.delete(item.id)
                if (settings.activeNp3RecipeId == item.id) settings.activeNp3RecipeId = null
                NlFeedback.show(this@RecipeLibraryActivity, "已删除 ${item.name}")
                render()
            }
        }
        actions.addView(fav)
        actions.addView(choose)
        actions.addView(del)
        card.addView(actions)
        return card
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, RecipeLibraryActivity::class.java))
        }
    }
}
