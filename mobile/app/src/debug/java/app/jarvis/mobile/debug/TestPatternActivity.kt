package app.jarvis.mobile.debug

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color

/** Full-screen animation (a sweeping bar and changing colours) so every captured frame differs. */
class TestPatternActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            var nanos by remember { mutableLongStateOf(0L) }
            LaunchedEffect(Unit) {
                while (true) withFrameNanos { nanos = it }
            }
            Canvas(Modifier.fillMaxSize()) {
                val t = (nanos / 1_000_000L) % 2000 / 2000f
                drawRect(Color(red = t, green = 0.2f, blue = 1f - t))
                val barWidth = size.width / 8
                drawRect(Color.White, topLeft = Offset((size.width - barWidth) * t, 0f), size = Size(barWidth, size.height))
                drawRect(Color.Black, topLeft = Offset(0f, (size.height - barWidth) * (1 - t)), size = Size(size.width, barWidth / 2))
            }
        }
    }
}
