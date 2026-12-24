package com.phanoos.hoshyardashcam.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.view.TextureView
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.NightsStay
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.phanoos.hoshyardashcam.AppViewModel
import com.phanoos.hoshyardashcam.R

/** Brightens dark pictures, e.g. of a drive at night. Changes only what is shown, never the video itself. */
object NightVision {
    const val MAX = 3
    private val GAIN = floatArrayOf(1f, 1.5f, 2.1f, 3f)
    private val LIFT = floatArrayOf(0f, 8f, 16f, 26f)

    /** Colors turn garish when a dark picture is brightened a lot. */
    private val SATURATION = floatArrayOf(1f, .95f, .85f, .7f)

    /** 4×5 color matrix (offsets 0..255) for a [level] from 1 to [MAX]. */
    internal fun matrix(level: Int): FloatArray {
        val l = level.coerceIn(0, MAX)
        val g = GAIN[l]
        val s = SATURATION[l]
        val gray = floatArrayOf(.213f * (1 - s), .715f * (1 - s), .072f * (1 - s))
        return FloatArray(20) { i ->
            val row = i / 5
            val col = i % 5
            when {
                row == 3 -> if (col == 3) 1f else 0f
                col == 4 -> LIFT[l]
                col == 3 -> 0f
                else -> g * (gray[col] + if (row == col) s else 0f)
            }
        }
    }

    private fun paint(level: Int): Paint? =
        if (level <= 0) null else Paint().apply { colorFilter = ColorMatrixColorFilter(matrix(level)) }

    fun colorFilter(level: Int): ColorFilter? = if (level <= 0) null else ColorFilter.colorMatrix(ColorMatrix(matrix(level)))

    /**
     * Brightens [view] on the screen, through the layout around it: with the filter on the view itself,
     * some Android versions put it into `view.bitmap` too, others do not.
     */
    fun show(view: TextureView, level: Int) {
        view.scaleX = if (Look.mirror != Look.turned) -1f else 1f
        view.scaleY = if (Look.turned) -1f else 1f
        val frame = view.parent as? View ?: return
        val paint = paint(level)
        frame.setLayerType(if (paint == null) View.LAYER_TYPE_NONE else View.LAYER_TYPE_HARDWARE, paint)
    }

    fun brighten(picture: Bitmap, level: Int): Bitmap {
        val p = paint(level) ?: return picture
        return Bitmap.createBitmap(picture.width, picture.height, Bitmap.Config.ARGB_8888).also { Canvas(it).drawBitmap(picture, 0f, 0f, p) }
    }

    /** The current picture as it is seen on the screen. */
    fun grab(view: TextureView, level: Int): Bitmap? = view.bitmap?.let { brighten(turn(it), level) }

    /** The picture mirrored or turned over like on the screen. */
    fun turn(picture: Bitmap): Bitmap {
        if (!Look.mirror && !Look.turned) return picture
        val m = Matrix().apply { setScale(if (Look.mirror != Look.turned) -1f else 1f, if (Look.turned) -1f else 1f) }
        return Bitmap.createBitmap(picture, 0, 0, picture.width, picture.height, m, false)
    }
}

/** Shows the night vision level on top of a video; each tap goes one level up, then back to off. */
@Composable
fun NightButton(vm: AppViewModel, modifier: Modifier = Modifier) {
    val level by vm.nightVision.collectAsStateWithLifecycle()
    Row(
        modifier.clip(CircleShape).background(Color.Black.copy(alpha = .55f))
            .clickable { vm.setNightVision((level + 1) % (NightVision.MAX + 1)) }.padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.NightsStay, stringResource(R.string.night_vision), Modifier.size(20.dp), tint = if (level > 0) Amber else Color.White)
        if (level > 0) {
            Spacer(Modifier.width(5.dp))
            Text("$level", color = Amber, style = MaterialTheme.typography.labelMedium)
        }
    }
}
