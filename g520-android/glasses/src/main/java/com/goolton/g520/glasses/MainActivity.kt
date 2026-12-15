package com.goolton.g520.glasses

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.goolton.content_sdk.ContentCenterManager
import java.util.Locale

/**
 * 眼镜端：滚轮按键、寻车页、ContentCenter 蓝牙通道、车云登录与控件能力。
 */
class MainActivity : AppCompatActivity() {
    private lateinit var statusView: TextView
    private lateinit var findCarView: FindCarView
    private lateinit var controls: LinearLayout
    private lateinit var buttons: List<Button>
    private lateinit var lockButton: Button
    private var focusIndex = 0
    private var contentReady = false
    private var findCarOpen = false
    private var ignoreClickUntil = 0L
    private var locationListening = false
    private var vehicleLocked = false
    private var accessToken: String? = null
    private var refreshToken: String? = null
    private val authRepository = AuthRepository()

    private val locationListener = LocationListener { location ->
        showStatus(formatLocation(location))
        Log.i(TAG, "location ${location.latitude},${location.longitude} acc=${location.accuracy}")
    }

    private val contentCallback = object : ContentCenterManager.Callback {
        override fun onCtrlReceive(msg: String) {
            Log.i(TAG, msg)
            val json = try {
                org.json.JSONObject(msg)
            } catch (e: Exception) {
                null
            }
            when (json?.optString("cmd")) {
                "ping" -> {
                    val replied = ContentCenterManager.sendCtrl("""{"action":"cmd","cmd":"pong"}""")
                    showStatus(if (replied) "已收到 ping，已回 pong" else "收到 ping，回包未发出")
                }
                else -> showStatus("手机消息 $msg")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        statusView = findViewById(R.id.tv_status)
        findCarView = findViewById(R.id.find_car_view)

        val loginButton = findViewById<Button>(R.id.btn_login)
        val locationButton = findViewById<Button>(R.id.btn_location)
        val findCarButton = findViewById<Button>(R.id.btn_find_car)
        lockButton = findViewById(R.id.btn_lock)
        buttons = listOf(
            loginButton,
            locationButton,
            findCarButton,
            lockButton
        )
        buttons.forEach { button ->
            button.setOnFocusChangeListener { view, hasFocus ->
                if (hasFocus) {
                    focusIndex = buttons.indexOf(view)
                    showStatus("当前：${(view as Button).text}")
                }
            }
        }

        controls = findViewById(R.id.controls)
        loginButton.setOnClickListener { startLogin() }
        locationButton.setOnClickListener { startLocationUpdates() }
        findCarButton.setOnClickListener {
            if (consumeIgnoredClick()) return@setOnClickListener
            if (findCarOpen) closeFindCar() else openFindCar()
        }
        lockButton.setOnClickListener { toggleLock() }
        focusIndex = buttons.indexOf(loginButton)
        selectButton(focusIndex)

        ContentCenterManager.addListener(contentCallback)
        ContentCenterManager.init(this) { connected ->
            contentReady = connected
            if (!locationListening) {
                showStatus(if (connected) "ContentCenter 已连接" else "ContentCenter 未连接，请在眼镜系统里运行")
            }
        }
        requestNeededPermissions()
    }

    override fun onResume() {
        super.onResume()
    }

    override fun onPause() {
        super.onPause()
    }

    override fun onDestroy() {
        stopLocationUpdates()
        ContentCenterManager.removeListener(contentCallback)
        ContentCenterManager.release(this)
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    moveFocus(if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) {
                    return true
                }
                buttons[focusIndex].performClick()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun moveFocus(delta: Int) {
        focusIndex = Math.floorMod(focusIndex + delta, buttons.size)
        selectButton(focusIndex)
    }

    private fun selectButton(index: Int) {
        val target = buttons[index]
        buttons.forEach { it.isSelected = false }
        target.post {
            buttons.forEach { it.isSelected = false }
            target.isSelected = true
            target.requestFocus()
            showStatus("当前：${target.text}")
        }
    }

    private fun openFindCar() {
        findCarOpen = true
        findCarView.setVehicle(SIMULATED_DISTANCE_METERS, SIMULATED_BEARING_DEGREES)
        findCarView.visibility = android.view.View.VISIBLE
        findCarView.bringToFront()
        statusView.bringToFront()
        controls.bringToFront()
        showStatus("模拟数据 · 车辆距离 ${SIMULATED_DISTANCE_METERS} 米 · 双击滚轮退出")
        Log.i(TAG, "find_car simulated distance=$SIMULATED_DISTANCE_METERS bearing=$SIMULATED_BEARING_DEGREES")
    }

    private fun closeFindCar() {
        findCarOpen = false
        findCarView.visibility = android.view.View.GONE
        showStatus("已退出智能找车")
    }

    private fun armIgnoreClick() {
        ignoreClickUntil = SystemClock.uptimeMillis() + 400
    }

    private fun consumeIgnoredClick(): Boolean {
        return SystemClock.uptimeMillis() < ignoreClickUntil
    }

    private fun startLogin() {
        showStatus("正在登录")
        authRepository.login(object : AuthRepository.Callback {
            override fun onLoggedIn(token: String, refresh: String) {
                accessToken = token
                refreshToken = refresh
                showStatus("已登录")
            }

            override fun onError(message: String) {
                showStatus("登录失败 $message")
            }
        })
    }

    private fun toggleLock() {
        vehicleLocked = !vehicleLocked
        lockButton.setText(if (vehicleLocked) R.string.unlock else R.string.lock)
        showStatus(if (vehicleLocked) "已锁车" else "已解锁")
    }

    private fun showKey(zh: String, en: String) {
        showStatus(if (isChinese()) zh else en)
    }

    private fun showStatus(text: String) {
        runOnUiThread {
            statusView.text = text
            val upX = ObjectAnimator.ofFloat(statusView, "scaleX", 1f, 1.08f)
            val upY = ObjectAnimator.ofFloat(statusView, "scaleY", 1f, 1.08f)
            val downX = ObjectAnimator.ofFloat(statusView, "scaleX", 1.08f, 1f)
            val downY = ObjectAnimator.ofFloat(statusView, "scaleY", 1.08f, 1f)
            listOf(upX, upY, downX, downY).forEach { it.duration = 120 }
            AnimatorSet().apply {
                playSequentially(upX, upY, downX, downY)
                start()
            }
        }
    }

    private fun requestNeededPermissions() {
        val missing = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION
        ).filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQUEST_PERMISSIONS)
        }
    }

    private fun startLocationUpdates() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION),
                REQUEST_PERMISSIONS
            )
            showStatus("正在申请定位权限")
            return
        }
        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        if (!manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            showStatus("系统 GPS 未开启")
            return
        }
        if (!locationListening) {
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locationListener)
            locationListening = true
        }
        val last = manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
        showStatus(if (last == null) "正在定位" else formatLocation(last))
    }

    private fun stopLocationUpdates() {
        if (!locationListening) return
        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        manager.removeUpdates(locationListener)
        locationListening = false
    }

    private fun formatLocation(location: Location): String {
        val latitude = "%.6f".format(Locale.US, location.latitude)
        val longitude = "%.6f".format(Locale.US, location.longitude)
        val sample = kotlin.math.abs(location.latitude - 37.422) < 0.01 &&
            kotlin.math.abs(location.longitude + 122.084) < 0.01
        return if (sample) {
            "默认样例坐标 $latitude, $longitude"
        } else {
            "纬度 $latitude 经度 $longitude"
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS) return
        val locationGranted = permissions.indices.any {
            permissions[it] == Manifest.permission.ACCESS_FINE_LOCATION &&
                grantResults[it] == PackageManager.PERMISSION_GRANTED
        }
        if (locationGranted) startLocationUpdates()
    }

    private fun isChinese(): Boolean = Locale.getDefault().language == Locale.CHINESE.language

    companion object {
        private const val TAG = "G520Glasses"
        private const val REQUEST_PERMISSIONS = 42
        private const val SIMULATED_DISTANCE_METERS = 28
        private const val SIMULATED_BEARING_DEGREES = 32f
    }
}
