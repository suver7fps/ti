package app.ti

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.VideoView
import androidx.activity.ComponentActivity
import java.io.File

/** Plays the freshly rendered timelapse. Back returns to the camera. */
class PlayerActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra("path") ?: return finish()
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val video = VideoView(this)
        root.addView(video, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        root.addView(TextView(this).apply {
            text = "Сохранено в Movies/${File(path).name}"
            setTextColor(0xFFFFD600.toInt()); textSize = 13f
            setPadding(24, 24, 24, 24)
        }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = (64 * resources.displayMetrics.density).toInt()
        })
        setContentView(root)
        video.setMediaController(MediaController(this).also { it.setAnchorView(video) })
        video.setVideoPath(path)
        video.setOnPreparedListener { it.isLooping = false; video.start() }
    }
}
