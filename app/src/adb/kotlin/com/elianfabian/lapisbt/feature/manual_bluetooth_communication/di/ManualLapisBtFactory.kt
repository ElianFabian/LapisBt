package com.elianfabian.lapisbt.feature.manual_bluetooth_communication.di

import android.content.Context
import com.elianfabian.lapisbt.LapisBt
import com.elianfabian.lapisbt.adb.newSimulatedInstanceOverAdb
import kotlinx.coroutines.CoroutineScope

internal fun newManualLapisBt(context: Context, scope: CoroutineScope): LapisBt =
	LapisBt.newSimulatedInstanceOverAdb(context, scope)
