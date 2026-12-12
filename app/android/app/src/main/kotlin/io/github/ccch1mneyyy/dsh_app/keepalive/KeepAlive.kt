package io.github.ccch1mneyyy.dsh_app.keepalive

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import io.github.ccch1mneyyy.dsh_app.MainActivity
import io.github.ccch1mneyyy.dsh_app.runtime.DshService
import io.github.ccch1mneyyy.dsh_app.runtime.RuntimeController

/**
 * 本地构建的常驻开关：开机、被系统杀掉、划掉最近任务之后都把 App 拉回来。
 *
 * 只用系统自带的手段，不依赖任何外部脚本：
 *  - 前台服务 [DshService] 已经是 START_STICKY，被回收后系统会重建；
 *  - AlarmManager 每分钟醒一次（`setAndAllowWhileIdle`，Doze 下会被拉长但不失效）；
 *  - JobScheduler 每 15 分钟兜底一次，`setPersisted` 让它在重启后仍然在；
 *  - 开机、解锁、覆盖安装都走 [KeepAliveReceiver]；
 *  - 划掉任务卡片时 DshService.onTaskRemoved 会再叫一次。
 */
internal object KeepAlive {
    const val ON = true

    const val ACTION_TICK = "io.github.ccch1mneyyy.dsh_app.KEEPALIVE_TICK"
    private const val WHY_TASK_REMOVED = "task-removed"

    private const val ALARM_REQUEST = 0x44534947
    private const val JOB_ID = 0x44534847
    private const val JOB_INTERVAL_MS = 15 * 60 * 1000L
    private const val ALARM_INTERVAL_MS = 60 * 1000L

    /**
     * 只在真的不在时拉起，**不重排任何东西**。
     * 给 Job 和广播这类"被系统叫醒"的路径用：它们醒来时链条已经在跑，
     * 再 schedule 一次就会和自己互相点火。
     */
    fun reviveIfDead(context: Context) {
        if (!ON) return
        val app = context.applicationContext
        if (alive(app)) return
        runCatching {
            val intent = Intent(app, DshService::class.java).setAction(DshService.ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(intent)
            else app.startService(intent)
        }
    }

    /** 只补「已经不在了」的那一份：活着的时候除了续上闹钟什么都不做。 */
    fun wake(context: Context, why: String) {
        if (!ON) return
        val app = context.applicationContext
        runCatching { schedule(app) }
        // 引擎还在跑：重新布好闹钟就退出，不重启、不弹界面。
        // 划掉最近任务只把服务当作唯一依据：那一瞬间阶段可能正在切换，不该被当成「死了」。
        if (why == WHY_TASK_REMOVED) {
            if (DshService.isRunning) return
        } else if (alive(app)) {
            return
        }
        runCatching {
            val intent = Intent(app, DshService::class.java).setAction(DshService.ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(intent)
            } else {
                app.startService(intent)
            }
        }
        // 界面只在「开机 / 解锁 / 覆盖安装」这三种真正主动的场景叫回来。
        // 划掉任务、被系统杀掉、闹钟兜底：只把引擎拉起来，绝不抢前台。
        if (mayShowUi(why) && !MainActivity.inForeground && Settings.canDrawOverlays(app)) {
            runCatching {
                app.startActivity(
                    Intent(app, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
        }
    }

    /** 只有这几种被动唤醒允许把界面带到前台。 */
    private fun mayShowUi(why: String): Boolean =
        why == Intent.ACTION_BOOT_COMPLETED ||
            why == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            why == Intent.ACTION_USER_PRESENT ||
            why == Intent.ACTION_MY_PACKAGE_REPLACED

    /** 服务在跑、且不是失败态，才算活着。装好没启动、启动失败都要重新拉。 */
    private fun alive(context: Context): Boolean {
        if (!DshService.isRunning) return false
        val phase = runCatching { RuntimeController.get(context).phase }.getOrNull() ?: return true
        return phase == RuntimeController.Phase.RUNNING ||
            phase == RuntimeController.Phase.STARTING ||
            phase == RuntimeController.Phase.STOPPING ||
            phase == RuntimeController.Phase.INSTALLING
    }

    /**
     * 布下一轮唤醒。**幂等**：已经有排队的 Job 就不再 schedule 一次。
     *
     * 曾经这里每次都无条件 js.schedule()，配 onStopJob 返回 true，形成
     * 「Job 跑 → wake → schedule → Job 又跑」的死循环，14.9 小时排了几万次，
     * 被系统判为 buggy app，拖垮 system_server。
     */
    fun schedule(context: Context) {
        if (!ON) return
        val app = context.applicationContext
        (app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager)?.let { am ->
            val at = System.currentTimeMillis() + ALARM_INTERVAL_MS
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarmIntent(app)) }
        }
        val js = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        // 已有排队的一律不动：周期性 Job 不需要每次续。
        if (runCatching { js.getPendingJob(JOB_ID) }.getOrNull() != null) return
        val info = runCatching {
            JobInfo.Builder(JOB_ID, ComponentName(app, KeepAliveJobService::class.java))
                .setPersisted(true)
                .setPeriodic(JOB_INTERVAL_MS)
                .build()
        }.getOrNull() ?: return
        runCatching { js.schedule(info) }
    }

    private fun alarmIntent(context: Context): PendingIntent {
        val intent = Intent(context, KeepAliveReceiver::class.java).setAction(ACTION_TICK)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, ALARM_REQUEST, intent, flags)
    }
}

/** 开机、解锁、覆盖安装、闹钟到期都从这里进来。 */
class KeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val wake = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_USER_PRESENT ||
            action == KeepAlive.ACTION_TICK ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        if (wake) KeepAlive.wake(context, action)
    }
}

/** JobScheduler 兜底：即使闹钟被厂商清掉，这个也会在 15 分钟内把它补回来。 */
class KeepAliveJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        // 只检查、只拉起，不再回头 schedule 自己
        KeepAlive.reviveIfDead(this)
        jobFinished(params, false)
        return false
    }

    // false = 不要因为这个被系统重新调度（返回 true 会和 schedule() 互相点火）
    override fun onStopJob(params: JobParameters?): Boolean = false
}
