package com.elianfabian.lapisbt.feature.manual_bluetooth_communication.di

import android.content.Context
import com.elianfabian.lapisbt.LapisBt
import kotlinx.coroutines.CoroutineScope

internal fun newManualLapisBt(context: Context, scope: CoroutineScope): LapisBt =
	LapisBt.newInstance(context)
