package win.milmanart.xmusic.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.widget.RemoteViews
import kotlin.math.max
import win.milmanart.xmusic.R
import win.milmanart.xmusic.tr

/** The 4×1 home-screen and lock-screen player: cover on the card's full height, the title line and the buttons. */
class PlayerWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = render(context)

    companion object {
        @Volatile private var cover: Bitmap? = null

        /** Redraws every placed widget from the player's current state; [art] replaces the cached cover. */
        fun render(context: Context, art: Bitmap? = null) {
            if (art != null) cover = coverFor(context, art)
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, PlayerWidget::class.java))
            if (ids.isEmpty()) return
            val player = (context.applicationContext as? XMusicApp)?.player ?: return
            val ui = player.ui.value
            val song = ui.current
            val v = RemoteViews(context.packageName, R.layout.widget_player)
            v.setTextViewText(R.id.w_title, when {
                song == null -> tr("Ничего не играет", "Nothing playing")
                song.artistLine.isBlank() -> song.title
                else -> "${song.title} · ${song.artistLine}"
            })
            cover?.let { v.setImageViewBitmap(R.id.w_cover, it) }
            v.setImageViewResource(R.id.w_like, if (player.liked.value) R.drawable.ic_w_heart else R.drawable.ic_w_heart_outline)
            v.setImageViewResource(R.id.w_focus, if (ui.vocalOff) R.drawable.ic_w_focus_on else R.drawable.ic_w_focus)
            v.setImageViewResource(R.id.w_play, if (ui.wantPlay) R.drawable.ic_w_pause else R.drawable.ic_w_play)
            for ((view, action) in listOf(
                R.id.w_like to PlaybackService.ACTION_LIKE,
                R.id.w_focus to PlaybackService.ACTION_FOCUS,
                R.id.w_prev to PlaybackService.ACTION_PREV,
                R.id.w_play to PlaybackService.ACTION_TOGGLE,
                R.id.w_next to PlaybackService.ACTION_NEXT,
            )) v.setOnClickPendingIntent(view, command(context, action))
            v.setOnClickPendingIntent(R.id.w_cover, open(context))
            manager.updateAppWidget(ids, v)
        }

        /**
         * The cover fills the card's height and its left edge is the card's own rounded edge. A RemoteViews ImageView
         * cannot clip itself, so the art is cropped to that box and rounded here ([COVER_DP] and [CARD_RADIUS_DP] are
         * the layout's own numbers).
         */
        private fun coverFor(context: Context, source: Bitmap): Bitmap {
            val density = context.resources.displayMetrics.density
            val size = (COVER_DP * density).toInt().coerceAtLeast(1)
            val radius = CARD_RADIUS_DP * density
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.clipPath(Path().apply {
                addRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()),
                    floatArrayOf(radius, radius, 0f, 0f, 0f, 0f, radius, radius), Path.Direction.CW)
            })
            val scale = max(size / source.width.toFloat(), size / source.height.toFloat())
            val w = source.width * scale
            val h = source.height * scale
            val left = (size - w) / 2f
            val top = (size - h) / 2f
            canvas.drawBitmap(source, null, RectF(left, top, left + w, top + h), null)
            return out
        }

        private fun command(c: Context, action: String): PendingIntent = PendingIntent.getService(
            c, action.hashCode(), Intent(c, PlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private fun open(c: Context): PendingIntent = PendingIntent.getActivity(
            c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private const val COVER_DP = 72
        private const val CARD_RADIUS_DP = 22
    }
}
