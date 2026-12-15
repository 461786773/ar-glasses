package com.goolton.g520.phone.ui.common

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.goolton.g520.core.model.ScannedDevice
import com.goolton.g520.phone.R

/**
 * 扫描到的设备列表。
 *
 * 按 RSSI 从强到弱展示，点一项即连接。列表本身不做过滤——
 * 现场常有同前缀的多台眼镜，交给用户看名称与信号强度自行判断。
 */
class DeviceListAdapter(
    private val onClick: (ScannedDevice) -> Unit
) : RecyclerView.Adapter<DeviceListAdapter.Holder>() {

    private var items: List<ScannedDevice> = emptyList()

    fun submit(list: List<ScannedDevice>) {
        items = list
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_scan_device, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val name: TextView = view.findViewById(R.id.device_name)
        private val address: TextView = view.findViewById(R.id.device_address)
        private val rssi: TextView = view.findViewById(R.id.device_rssi)

        fun bind(device: ScannedDevice) {
            name.text = device.displayName
            address.text = device.address
            rssi.text = itemView.context.getString(R.string.scan_rssi, device.rssi)
            itemView.setOnClickListener { onClick(device) }
        }
    }

    companion object {
        fun attach(listView: RecyclerView, adapter: DeviceListAdapter) {
            listView.layoutManager = LinearLayoutManager(listView.context)
            listView.adapter = adapter
        }
    }
}
