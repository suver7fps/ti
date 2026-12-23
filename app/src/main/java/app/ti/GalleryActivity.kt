package app.ti

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * All saved photos, newest first.
 * Tap opens a photo (‹ › to step, «Удалить» to delete). Long-press starts multi-select for bulk delete.
 * «Видео» opens the timelapse made of all photos.
 */
class GalleryActivity : ComponentActivity() {

    private var photos: List<File> = emptyList()
    private val selected = linkedSetOf<String>()
    private var viewing = -1 // index in photos, or -1 when the grid is shown

    private lateinit var grid: GridView
    private lateinit var adapter: Adapter
    private lateinit var title: TextView
    private lateinit var leftBtn: TextView
    private lateinit var deleteBtn: TextView
    private lateinit var videoBtn: TextView
    private lateinit var empty: TextView
    private lateinit var viewer: View
    private lateinit var viewerImage: ImageView
    private lateinit var viewerTitle: TextView

    private val thumbs = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val loading = mutableSetOf<String>()
    private val dateFmt = SimpleDateFormat("d MMMM yyyy, HH:mm", Locale.forLanguageTag("ru"))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    viewing >= 0 -> closeViewer()
                    selected.isNotEmpty() -> { selected.clear(); refreshBar(); adapter.notifyDataSetChanged() }
                    else -> finish()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        lifecycleScope.launch {
            photos = withContext(Dispatchers.IO) { Storage.photos().reversed().also { FrameStore.prune(this@GalleryActivity, it) } }
            photos.forEach { FrameStore.meta(this@GalleryActivity, it) } // so that «Видео» starts playing at once
            selected.retainAll(photos.map { it.name }.toSet())
            adapter.notifyDataSetChanged()
            empty.visibility = if (photos.isEmpty()) View.VISIBLE else View.GONE
            if (viewing >= photos.size) viewing = photos.size - 1
            if (viewing >= 0) showPhoto(viewing)
            refreshBar()
        }
    }

    // ---------------------------------------------------------------- delete

    private fun confirmDelete(files: List<File>) {
        if (files.isEmpty()) return
        val what = if (files.size == 1) "этот снимок" else "${files.size} ${plural(files.size)}"
        AlertDialog.Builder(this)
            .setTitle("Удалить $what?")
            .setMessage("Снимок удалится с телефона вместе с чистой копией. Восстановить его будет нельзя.")
            .setPositiveButton("Удалить") { _, _ -> delete(files) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun delete(files: List<File>) {
        lifecycleScope.launch {
            val failed = withContext(Dispatchers.IO) { files.count { !Storage.delete(it) } }
            files.forEach { thumbs.remove(it.name); selected.remove(it.name) }
            if (failed > 0) toast("Не удалось удалить: $failed") else toast("Удалено: ${files.size}")
            if (viewing >= 0 && photos.size - files.size <= 0) closeViewer()
            reload()
        }
    }

    private fun plural(n: Int): String {
        val m10 = n % 10; val m100 = n % 100
        return when {
            m10 == 1 && m100 != 11 -> "снимок"
            m10 in 2..4 && m100 !in 12..14 -> "снимка"
            else -> "снимков"
        }
    }

    // ---------------------------------------------------------------- viewer

    private fun openViewer(index: Int) {
        viewing = index
        viewer.visibility = View.VISIBLE
        showPhoto(index)
        refreshBar()
    }

    private fun closeViewer() {
        viewing = -1
        viewer.visibility = View.GONE
        viewerImage.setImageDrawable(null)
        refreshBar()
    }

    private fun showPhoto(index: Int) {
        val f = photos.getOrNull(index) ?: return closeViewer()
        viewerTitle.text = "${dateFmt.format(Storage.dateOf(f))}   ·   ${index + 1} из ${photos.size}"
        thumbs.get(f.name)?.let { viewerImage.setImageBitmap(it) }
        lifecycleScope.launch {
            val full = withContext(Dispatchers.IO) { Storage.decode(f, 1080) }
            if (viewing == index && full != null) viewerImage.setImageBitmap(full)
        }
    }

    private fun step(delta: Int) {
        val next = viewing + delta
        if (next in photos.indices) { viewing = next; showPhoto(next) }
    }

    // ---------------------------------------------------------------- top bar

    private fun refreshBar() {
        videoBtn.visibility = if (viewing < 0 && selected.isEmpty() && photos.isNotEmpty()) View.VISIBLE else View.GONE
        when {
            viewing >= 0 -> {
                title.text = "Снимок"
                leftBtn.text = "←"
                deleteBtn.text = "Удалить"
                deleteBtn.visibility = View.VISIBLE
            }
            selected.isNotEmpty() -> {
                title.text = "Выбрано: ${selected.size}"
                leftBtn.text = "✕"
                deleteBtn.text = "Удалить"
                deleteBtn.visibility = View.VISIBLE
            }
            else -> {
                title.text = "Снимки: ${photos.size}"
                leftBtn.text = "←"
                deleteBtn.visibility = View.GONE
            }
        }
    }

    private fun onDeleteClicked() {
        when {
            viewing >= 0 -> photos.getOrNull(viewing)?.let { confirmDelete(listOf(it)) }
            selected.isNotEmpty() -> confirmDelete(photos.filter { it.name in selected })
        }
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun pill(color: Int) = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(color) }

    private fun barButton(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text; setTextColor(Color.WHITE); textSize = 20f; gravity = Gravity.CENTER
        minWidth = dp(48); minHeight = dp(48)
        setOnClickListener { onClick() }
    }

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(column, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.setOnApplyWindowInsetsListener { _, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            column.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(12), dp(4))
        }
        leftBtn = barButton("←") { onBackPressedDispatcher.onBackPressed() }
        title = TextView(this).apply { setTextColor(Color.WHITE); textSize = 18f; setPadding(dp(8), 0, 0, 0) }
        deleteBtn = TextView(this).apply {
            text = "Удалить"; setTextColor(Color.WHITE); textSize = 15f; gravity = Gravity.CENTER
            background = pill(0xCCE53935.toInt()); setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            setOnClickListener { onDeleteClicked() }
        }
        videoBtn = TextView(this).apply {
            text = "Видео"; setTextColor(Color.BLACK); textSize = 15f; gravity = Gravity.CENTER
            background = pill(ImageUtils.YELLOW); setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            setOnClickListener { startActivity(Intent(this@GalleryActivity, VideoActivity::class.java)) }
        }
        bar.addView(leftBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        bar.addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        bar.addView(deleteBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        bar.addView(videoBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        column.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val content = FrameLayout(this)
        column.addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        adapter = Adapter()
        grid = GridView(this).apply {
            numColumns = 3
            horizontalSpacing = dp(2); verticalSpacing = dp(2)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            this.adapter = this@GalleryActivity.adapter
            setOnItemClickListener { _, _, pos, _ ->
                if (selected.isNotEmpty()) toggle(pos) else openViewer(pos)
            }
            setOnItemLongClickListener { _, _, pos, _ -> toggle(pos); true }
        }
        content.addView(grid, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        empty = TextView(this).apply {
            text = "Снимков пока нет"; setTextColor(0xFF888888.toInt()); textSize = 16f; gravity = Gravity.CENTER
            visibility = View.GONE
        }
        content.addView(empty, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // Single-photo viewer over the grid
        viewerImage = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        viewerTitle = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER }
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(barButton("‹") { step(+1) }.apply { textSize = 34f }, LinearLayout.LayoutParams(dp(64), dp(56)))
            addView(viewerTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(barButton("›") { step(-1) }.apply { textSize = 34f }, LinearLayout.LayoutParams(dp(64), dp(56)))
        }
        viewer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK); visibility = View.GONE; isClickable = true
            addView(viewerImage, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(nav, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        content.addView(viewer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        return root
    }

    private fun toggle(pos: Int) {
        val name = photos.getOrNull(pos)?.name ?: return
        if (!selected.remove(name)) selected.add(name)
        adapter.notifyDataSetChanged()
        refreshBar()
    }

    /** 3:4 thumbnail cell with a selection badge. */
    private inner class Cell(context: Context) : FrameLayout(context) {
        val image = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0xFF222222.toInt()) }
        val shade = View(context).apply { setBackgroundColor(0x66000000) }
        val check = TextView(context).apply {
            text = "✓"; setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFFE53935.toInt()) }
        }
        var name: String? = null

        init {
            addView(image, LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(shade, LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(check, LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(w * 4 / 3, MeasureSpec.EXACTLY))
        }
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = photos.size
        override fun getItem(position: Int) = photos[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val cell = (convertView as? Cell) ?: Cell(this@GalleryActivity)
            val f = photos[position]
            cell.name = f.name
            val isSel = f.name in selected
            cell.shade.visibility = if (isSel) View.VISIBLE else View.GONE
            cell.check.visibility = if (isSel) View.VISIBLE else View.GONE

            val cached = thumbs.get(f.name)
            if (cached != null) {
                cell.image.setImageBitmap(cached)
            } else {
                cell.image.setImageDrawable(null)
                // Set the thumbnail straight into the cell (if it still shows this photo) instead of
                // notifyDataSetChanged(): relayouts while thumbnails stream in made taps land on the wrong cell.
                if (loading.add(f.name)) {
                    lifecycleScope.launch {
                        val bmp = withContext(Dispatchers.IO) { Storage.decode(f, 300) }
                        loading.remove(f.name)
                        if (bmp != null) {
                            thumbs.put(f.name, bmp)
                            for (i in 0 until grid.childCount) {
                                val c = grid.getChildAt(i) as? Cell ?: continue
                                if (c.name == f.name) c.image.setImageBitmap(bmp)
                            }
                        }
                    }
                }
            }
            return cell
        }
    }
}
