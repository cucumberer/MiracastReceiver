package top.jast.miracastreceiver.castplus

import com.huawei.castpluskit.DeviceInfo

/** Leave the SDK's null priority list intact on the proven LAN path. */
internal fun discoveryDevice(name: String, preferred: String?): DeviceInfo =
    DeviceInfo(name, DeviceInfo.TYPE_TV).apply {
        if (!preferred.isNullOrBlank()) setNetworkPortPriority(arrayListOf(preferred))
    }
