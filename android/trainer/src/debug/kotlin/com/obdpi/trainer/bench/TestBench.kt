package com.obdpi.trainer.bench

import com.obdpi.client.toJsonElement
import com.obdpi.core.Gateway
import com.obdpi.core.config.ConfigLoader
import java.io.File
import kotlinx.serialization.json.JsonObject

/**
 * Runs the real gateway core with its simulated car inside the Trainer process, so an exercise can be tried
 * without the OBD Gateway app, a PC or a vehicle. Decoding, interlock and WebSocket are the shipped ones.
 *
 * The car stands still in N with the parking brake pulled and does nothing until a control is used.
 * [start] and [stop] block, so keep them off the main thread.
 */
internal class TestBench(private val profile: File, private val port: Int = PORT) {
    private val controls = LinkedHashMap<String, Any>()
    private var gateway: Gateway? = null

    val url: String @Synchronized get() = "ws://127.0.0.1:${gateway?.port ?: port}"

    @Synchronized
    fun start() {
        if (gateway != null) return
        val config = ConfigLoader.load(profile).apply {
            transport.simulator.scenario = "idle"
            publisher.host = "127.0.0.1"
            publisher.port = port
            logging.candump = false
            logging.signalsCsv = false
        }
        gateway = Gateway(config, platform = "trainer-bench").also {
            it.start()
            if (controls.isNotEmpty()) it.apply(controls)
        }
    }

    @Synchronized
    fun stop() {
        gateway?.stop()
        gateway = null
    }

    /** Same names and limits as the contract's `sim_set` command. Values survive a restart. */
    @Synchronized
    fun set(vararg values: Pair<String, Any>) {
        controls.putAll(values)
        gateway?.apply(controls)
    }

    private fun Gateway.apply(values: Map<String, Any>) {
        transport.control("sim_set", toJsonElement(values) as JsonObject)
    }

    companion object {
        /** Next to the gateway's 8765 so both can run on one device. */
        const val PORT = 8766
    }
}
