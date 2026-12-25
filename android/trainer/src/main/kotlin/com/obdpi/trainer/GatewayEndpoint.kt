package com.obdpi.trainer

import android.os.SystemClock
import com.obdpi.client.VehicleClient

/** Where the screens look for the gateway. Debug builds can point this at the built-in test source. */
internal object GatewayEndpoint {
    @Volatile
    var url: String = VehicleClient.DEFAULT_URL

    fun connect(): VehicleClient = VehicleClient(url, clock = SystemClock::elapsedRealtime).start()
}
