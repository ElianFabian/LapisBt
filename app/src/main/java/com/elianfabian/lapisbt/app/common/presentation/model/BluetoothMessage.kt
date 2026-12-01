package com.elianfabian.lapisbt.app.common.presentation.model

data class BluetoothMessage(
	val senderName: String?,
	val senderAddress: String,
	val content: String,
	val isRead: Boolean,
	val isFromLocalUser: Boolean = false,
)
