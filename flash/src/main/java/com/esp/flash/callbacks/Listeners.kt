package com.esp.flash.callbacks

import com.esp.flash.FlashException
import com.esp.flash.FlashProgress
import com.esp.flash.FlashResult
import com.esp.flash.FlashState
import com.esp.flash.usb.UsbDeviceInfo
import com.esp.flash.util.FlashLogger

interface DeviceListener {
    fun onDeviceAttached(device: UsbDeviceInfo)
    fun onDeviceDetached(device: UsbDeviceInfo)
}

interface FlashListener {
    fun onProgress(progress: FlashProgress)
    fun onStateChanged(state: FlashState)
    fun onComplete(result: FlashResult)
    fun onError(error: FlashException)
}

fun interface LogListener {
    fun onLog(entry: FlashLogger.LogEntry)
}
