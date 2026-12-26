package com.saatiril.andro

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log

/**
 * ═════════════════════════════════════════════════════════════════════════
 * AlphaBooth 1:1 port — the "instantly active when USB is plugged" magic.
 * ═════════════════════════════════════════════════════════════════════════
 *
 * A no-UI activity declared in the manifest with the
 * USB_DEVICE_ATTACHED intent-filter (plus the device_filter resource that
 * matches Sony Alpha cameras + PTP still-image devices).
 *
 * The moment the USB-C cable is plugged into the phone, Android starts
 * this activity (or routes to the already-running app). It forwards the
 * attach event to MainActivity — which immediately auto-connects the Sony
 * camera (live view + physical shutter active with ZERO user interaction,
 * exactly like AlphaBooth: "langsung aktif ketika USB di colok").
 *
 * First-ever plug: Android shows the standard USB permission dialog once
 * ("Izinkan Saatiril mengakses perangkat USB?"). After allowing it once,
 * every subsequent plug is fully instant.
 *
 * Audited from AlphaBooth's UsbAttachActivity.kt (decompiled):
 *   - reads the "device" extra from the attach intent
 *   - launches MainActivity with action = USB_DEVICE_ATTACHED + the device
 *   - finish() immediately (no UI, no history, excluded from recents)
 */
class UsbAttachActivity : Activity() {

    companion object {
        private const val TAG = "UsbAttachActivity"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val action = intent?.action
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED == action) {
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            Log.i(TAG, "USB device attached — forwarding to MainActivity " +
                "(${device?.productName ?: device?.deviceName ?: "unknown"})")

            val launchIntent = Intent(this, MainActivity::class.java).apply {
                this.action = UsbManager.ACTION_USB_DEVICE_ATTACHED
                if (device != null) {
                    putExtra(UsbManager.EXTRA_DEVICE, device)
                }
                // MainActivity is launchMode=singleTask: if the app is already
                // running this delivers onNewIntent() to the live instance;
                // otherwise it cold-starts the app (onCreate receives it).
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            runCatching { startActivity(launchIntent) }
                .onFailure { Log.w(TAG, "Could not forward USB attach: ${it.message}") }
        }
        finish()
    }
}
