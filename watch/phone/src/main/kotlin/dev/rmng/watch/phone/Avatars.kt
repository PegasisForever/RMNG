package dev.rmng.watch.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.IconCompat
import dev.rmng.watch.phone.ui.RmngColors
import dev.rmng.watch.shared.Agent
import java.util.concurrent.ConcurrentHashMap

/** An agent's mark on its round avatar: what the feed row and the notification sender show. */
data class AgentMark(@DrawableRes val drawable: Int, @ColorInt val background: Int, @ColorInt val tint: Int? = null) {
    companion object {
        fun of(agent: Agent?): AgentMark = when (agent) {
            Agent.CLAUDE -> AgentMark(R.drawable.ic_agent_claude, RmngColors.ClaudeAvatar.toArgb())
            Agent.CODEX -> AgentMark(R.drawable.ic_agent_codex, RmngColors.CodexAvatar.toArgb())
            Agent.CURSOR -> AgentMark(R.drawable.ic_agent_cursor, RmngColors.CursorAvatar.toArgb())
            Agent.UNKNOWN, null -> AgentMark(R.drawable.ic_stat_rmng, RmngColors.Surface.toArgb(), tint = RmngColors.OnSurface.toArgb())
        }
    }
}

/**
 * Bitmap avatars for the MessagingStyle sender. A bitmap, unlike a resource icon, survives
 * the bridge to the watch, which has none of this app's resources.
 */
object Avatars {
    private const val SIZE_PX = 192

    /** The mark fills this share of the avatar's width. */
    private const val MARK_SHARE = 0.56f

    private val cache = ConcurrentHashMap<Agent, Bitmap>()

    fun icon(context: Context, agent: Agent?): IconCompat =
        IconCompat.createWithBitmap(bitmap(context, agent ?: Agent.UNKNOWN))

    fun bitmap(context: Context, agent: Agent): Bitmap = cache.getOrPut(agent) { draw(context, AgentMark.of(agent)) }

    private fun draw(context: Context, mark: AgentMark): Bitmap {
        val bitmap = createBitmap(SIZE_PX, SIZE_PX)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = mark.background }
        canvas.drawCircle(SIZE_PX / 2f, SIZE_PX / 2f, SIZE_PX / 2f, paint)
        val drawable = ContextCompat.getDrawable(context, mark.drawable)?.mutate() ?: return bitmap
        mark.tint?.let { drawable.setTint(it) }
        val side = (SIZE_PX * MARK_SHARE).toInt()
        val inset = (SIZE_PX - side) / 2
        drawable.setBounds(inset, inset, inset + side, inset + side)
        drawable.draw(canvas)
        return bitmap
    }
}
