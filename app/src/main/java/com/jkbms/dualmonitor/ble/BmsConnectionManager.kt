package com.jkbms.dualmonitor.ble

import android.content.Context
import com.jkbms.dualmonitor.model.EnergyHistoryManager
import com.jkbms.dualmonitor.model.TotalBankData
import com.jkbms.dualmonitor.network.Esp32GatewayClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

class BmsConnectionManager(context: Context) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    val bms1 = BmsConnection("B1", context, scope)
    val bms2 = BmsConnection("B2", context, scope)
    val energyHistory = EnergyHistoryManager(context, scope)

    val gatewayClient: Esp32GatewayClient = Esp32GatewayClient(
        context = context,
        scope = scope,
        onDataReceived = { gB1, gB2, gBank, gDaily ->
            bms1.updateFromExternal(gB1)
            bms2.updateFromExternal(gB2)
            energyHistory.syncFromGateway(gDaily)
        },
        onHistoryReceived = { gYesterday ->
            energyHistory.syncYesterdayFromGateway(gYesterday)
        },
        onBatchHistoryReceived = { records ->
            energyHistory.syncFullHistoryBatch(records)
        }
    )

    val isGatewayMode = gatewayClient.isGatewayConnected
    val blePaused = gatewayClient.blePaused
    val bleRemainingSec = gatewayClient.bleRemainingSec
    val telemetryTimestamp = gatewayClient.telemetryTimestamp
    val uptimeSec = gatewayClient.uptimeSec
    val watchdogOfflineSec = gatewayClient.watchdogOfflineSec

    // Battery 1 (Angono) and Battery 2 (Malapatan) are on different panels: never combine them.
    // This "bank" is Battery 1 only (it matches what the Angono ESP32 logs for energy history).
    val totalBankState: StateFlow<TotalBankData> = bms1.bmsState.map { b1 ->
        val active = b1.voltage > 1.0f
        TotalBankData(
            voltage = if (active) b1.voltage else 0f,
            current = if (active) b1.current else 0f,
            power = if (active) b1.power else 0f,
            capacityWeightedSoc = if (active) b1.soc.coerceIn(0, 100) else 0,
            remainingCapacityAh = if (active) b1.remainingCapacityAh else 0f,
            nominalCapacityAh = if (active) b1.nominalCapacityAh else 0f
        )
    }.stateIn(scope, SharingStarted.Eagerly, TotalBankData())

    fun releaseBle(seconds: Int = 600) {
        scope.launch { gatewayClient.releaseBle(seconds) }
    }

    fun resumeBle() {
        scope.launch { gatewayClient.resumeBle() }
    }

    fun forceReconnectBle() {
        scope.launch { gatewayClient.forceReconnectBle() }
    }

    fun rebootGateway() {
        scope.launch { gatewayClient.rebootGateway() }
    }

    suspend fun refreshConnection() {
        val gwOk = gatewayClient.refresh()
        if (!gwOk) {
            bms1.reconnect()
            bms2.reconnect()
        }
    }

    fun disconnectAll() {
        gatewayClient.stopPolling()
    }
}
