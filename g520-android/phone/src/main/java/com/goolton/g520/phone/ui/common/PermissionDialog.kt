package com.goolton.g520.phone.ui.common

import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.provider.Settings
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.goolton.g520.phone.R

/** M06 权限引导弹窗：页面级弹窗，不是系统 Toast。 */
object PermissionDialog {

    fun show(activity: AppCompatActivity) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_permission, null)
        val dialog = Dialog(activity)
        dialog.setContentView(view)
        dialog.setCancelable(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.4f)
        }
        view.findViewById<android.view.View>(R.id.btn_later).setOnClickListener { dialog.dismiss() }
        view.findViewById<android.view.View>(R.id.btn_settings).setOnClickListener {
            dialog.dismiss()
            activity.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", activity.packageName, null)
                }
            )
        }
        dialog.show()
    }
}
