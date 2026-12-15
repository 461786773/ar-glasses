package com.goolton.g520.phone

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.goolton.ble.GDBleConfig
import com.goolton.ble.GDBleSdk
import com.goolton.g520.phone.data.AppContainer

class G520App : Application() {

    lateinit var container: AppContainer
        private set

    private var startedActivities = 0

    override fun onCreate() {
        super.onCreate()
        GDBleSdk.init(this, GDBleConfig())
        container = AppContainer(this)

        // 启动即在后台装配质检模型：等用户真的去筛照片时，ORT 会话已经就绪。
        // 放到独立低优先级线程，不占用主线程，也不和首帧抢 CPU。
        // 这里只做「提前」，不做「加速」——总耗时不变，只是挪出了关键路径；
        // 计时与失败降级都在 AppContainer.warmUpQc() 内部完成。
        Thread(container::warmUpQc, "qc-warmup").apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
        }.start()

        // 退后台停止 EEG（D7）；多个页面之间切换不算退后台
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                startedActivities++
            }

            override fun onActivityStopped(activity: Activity) {
                startedActivities--
                if (startedActivities <= 0) {
                    startedActivities = 0
                    container.eeg.stop()
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}
