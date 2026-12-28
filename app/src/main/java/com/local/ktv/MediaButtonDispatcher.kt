package com.local.ktv

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent

/**
 * 车载蓝牙 / 方向盘媒体按键的统一入口。
 *
 * 车机蓝牙 AVRCP 一般把"向下拨/下一曲"映射为 KEYCODE_MEDIA_NEXT，
 * "向上拨/上一曲"映射为 KEYCODE_MEDIA_PREVIOUS；不同车机还会用
 * FAST_FORWARD / REWIND / SKIP_FORWARD / SKIP_BACKWARD，这里一并归一。
 *
 * 前台时直接回调 Activity，后台时通过 singleInstance + SINGLE_TOP 唤起
 * Activity 并走 onNewIntent，保证车机把 KTV 切到后台后按键依然有效。
 */
object MediaButtonDispatcher {
    const val CMD_NEXT = "next"
    const val CMD_PREVIOUS = "previous"
    const val CMD_PLAY_PAUSE = "play_pause"
    const val EXTRA_COMMAND = "ktv_media_command"

    private const val DEDUPE_MS = 300L

    fun interface CommandListener {
        fun onMediaCommand(command: String)
    }

    @Volatile private var listener: CommandListener? = null
    @Volatile private var lastKeyCode = -1
    @Volatile private var lastAt = 0L

    fun register(listener: CommandListener) {
        this.listener = listener
    }

    fun unregister(listener: CommandListener) {
        if (this.listener === listener) this.listener = null
    }

    /** 把媒体键码归一化为命令，null 表示不是本模块关心的按键。 */
    fun commandOf(keyCode: Int): String? = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
        KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> CMD_NEXT
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_MEDIA_REWIND,
        KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> CMD_PREVIOUS
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_HEADSETHOOK -> CMD_PLAY_PAUSE
        else -> null
    }

    /** @return true 表示该按键已由本模块接管。 */
    fun dispatch(context: Context, keyCode: Int, source: String): Boolean {
        val command = commandOf(keyCode) ?: return false
        val now = SystemClock.elapsedRealtime()
        // 蓝牙拨杆长按会连发 ACTION_DOWN，且 MediaSession 与广播可能重复投递。
        if (keyCode == lastKeyCode && now - lastAt < DEDUPE_MS) return true
        lastKeyCode = keyCode
        lastAt = now
        RuntimeLog.i("MediaButton", "车载蓝牙按键 keyCode=$keyCode 命令=$command 来源=$source")
        val active = listener
        if (active != null) {
            active.onMediaCommand(command)
        } else {
            val intent = Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_COMMAND, command)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            runCatching { context.startActivity(intent) }
                .onFailure { RuntimeLog.w("MediaButton", "唤起 MainActivity 失败: ${it.message}") }
        }
        return true
    }

    /** MediaSession 不活跃时，系统用这个 PendingIntent 把媒体按键送回本应用。 */
    fun mediaButtonPendingIntent(context: Context): PendingIntent {
        val intent = Intent(Intent.ACTION_MEDIA_BUTTON)
            .setClass(context, MediaButtonReceiver::class.java)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getBroadcast(context, 1, intent, flags)
    }
}
