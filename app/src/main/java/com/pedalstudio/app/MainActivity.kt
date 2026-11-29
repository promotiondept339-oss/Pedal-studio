package com.pedalstudio.app

import android.app.Activity
import android.app.PendingIntent
import android.content.*
import android.hardware.usb.*
import android.os.Build
import android.os.Bundle
import android.webkit.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var usb: UsbManager
    private val actionUsbPermission = "com.pedalstudio.app.USB_PERMISSION"
    private data class Link(val device: UsbDevice, val connection: UsbDeviceConnection, val out: UsbEndpoint, val input: UsbEndpoint, val intf: UsbInterface, @Volatile var running: Boolean = true)
    private val links = ConcurrentHashMap<String, Link>()
    private val openErrors = ConcurrentHashMap<String, String>()

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != actionUsbPermission) return
            val device = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java) else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (device != null && granted) openDevice(device)
            val name = device?.deviceName ?: ""
            val ok = device != null && links.containsKey(device.deviceName)
            val reason = if (ok) "" else device?.let { openErrors[it.deviceName] ?: "USB permission denied" } ?: "USB device unavailable"
            runOnUiThread { web.evaluateJavascript("window.onUsbMidiPermission && window.onUsbMidiPermission(${JSONObject.quote(name)}, $ok, ${JSONObject.quote(reason)})", null) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(USB_SERVICE) as UsbManager
        val filter = IntentFilter(actionUsbPermission)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permissionReceiver, filter, RECEIVER_NOT_EXPORTED) else @Suppress("DEPRECATION") registerReceiver(permissionReceiver, filter)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = true
        web.webChromeClient = WebChromeClient()
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(UsbMidiBridge(), "AndroidMidi")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
    }

    inner class UsbMidiBridge {
        @JavascriptInterface fun listDevices(): String {
            val arr = JSONArray()
            usb.deviceList.values.forEach { d ->
                val midi = findMidiInterface(d)
                val o = JSONObject()
                o.put("id", d.deviceName); o.put("name", d.productName ?: d.deviceName)
                o.put("vendorId", d.vendorId); o.put("productId", d.productId)
                o.put("manufacturer", d.manufacturerName ?: "")
                o.put("midi", midi != null); o.put("connected", links.containsKey(d.deviceName))
                val interfaces = JSONArray()
                for (i in 0 until d.interfaceCount) {
                    val x = d.getInterface(i)
                    interfaces.put("if$i class=${x.interfaceClass}/sub=${x.interfaceSubclass}/proto=${x.interfaceProtocol}, endpoints=${x.endpointCount}")
                }
                o.put("interfaces", interfaces)
                arr.put(o)
            }
            return arr.toString()
        }
        @JavascriptInterface fun connect(deviceName: String): String {
            val d = usb.deviceList[deviceName] ?: return "Device not found"
            if (links.containsKey(deviceName)) return "Already connected"
            if (usb.hasPermission(d)) {
                val ok = openDevice(d)
                return if (ok) "Connected" else "Cannot open MIDI: ${openErrors[deviceName] ?: "unknown USB error"}"
            }
            val intent = Intent(actionUsbPermission).setPackage(packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this@MainActivity, d.deviceId, intent, flags)
            usb.requestPermission(d, pi)
            return "Permission requested"
        }
        @JavascriptInterface fun disconnect(deviceName: String) { closeDevice(deviceName) }
        @JavascriptInterface fun send(deviceName: String, json: String): String {
            val link = links[deviceName] ?: return "Not connected"
            return try {
                val a = JSONArray(json); val bytes = ByteArray(a.length()) { i -> a.getInt(i).toByte() }
                val packets = toUsbMidiPackets(bytes)
                val result = link.connection.bulkTransfer(link.out, packets, packets.size, 3000)
                if (result < 0) "USB send failed ($result)" else "Sent ${bytes.size} MIDI bytes"
            } catch (e: Exception) { "Send error: ${e.message}" }
        }
    }

    private fun findMidiInterface(d: UsbDevice): UsbInterface? {
        for (i in 0 until d.interfaceCount) {
            val x = d.getInterface(i)
            if (x.interfaceClass == 1 && x.interfaceSubclass == 3) return x
        }
        return null
    }

    private fun openDevice(d: UsbDevice): Boolean {
        if (links.containsKey(d.deviceName)) return true
        openErrors.remove(d.deviceName)
        val intf = findMidiInterface(d)
        if (intf == null) {
            val details = (0 until d.interfaceCount).joinToString("; ") { i ->
                val x = d.getInterface(i)
                "if$i class=${x.interfaceClass}/sub=${x.interfaceSubclass}/proto=${x.interfaceProtocol} endpoints=${x.endpointCount}"
            }
            openErrors[d.deviceName] = "No USB-MIDI 1.0 interface (class 1, subclass 3). ${details.ifEmpty { "Device exposes no interfaces" }}"
            return false
        }
        var out: UsbEndpoint? = null; var input: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_OUT) out = ep else input = ep
            }
        }
        if (out == null || input == null) {
            val eps = (0 until intf.endpointCount).joinToString("; ") { i ->
                val ep = intf.getEndpoint(i)
                "ep$i type=${ep.type} dir=${ep.direction} maxPacket=${ep.maxPacketSize}"
            }
            openErrors[d.deviceName] = "MIDI interface found, but bulk IN and OUT endpoints are required. ${eps.ifEmpty { "No endpoints" }}"
            return false
        }
        val conn = usb.openDevice(d)
        if (conn == null) { openErrors[d.deviceName] = "Android UsbManager.openDevice returned null. Reconnect, grant permission, and check OTG power."; return false }
        if (!conn.claimInterface(intf, true)) { conn.close(); openErrors[d.deviceName] = "Android could not claim MIDI interface ${intf.id}. Another app may be using it."; return false }
        val link = Link(d, conn, out!!, input!!, intf)
        links[d.deviceName] = link
        thread(name = "usb-midi-${d.deviceId}") { readLoop(link) }
        return true
    }

    private fun closeDevice(name: String) {
        val l = links.remove(name) ?: return
        l.running = false
        try { l.connection.releaseInterface(l.intf) } catch (_: Exception) {}
        try { l.connection.close() } catch (_: Exception) {}
    }

    private fun readLoop(l: Link) {
        val buf = ByteArray(maxOf(64, l.input.maxPacketSize * 8))
        val sysex = ByteArrayOutputStream()
        while (l.running) {
            val n = try { l.connection.bulkTransfer(l.input, buf, buf.size, 250) } catch (_: Exception) { -1 }
            if (n <= 0) continue
            var p = 0
            while (p + 3 < n) {
                val cin = buf[p].toInt() and 0x0f
                val count = when (cin) { 0x2,0x6,0xC,0xD -> 2; 0x5,0xF -> 1; else -> 3 }
                val data = ByteArray(count) { buf[p+1+it] }
                if (cin == 0x4 || cin == 0x5 || cin == 0x6 || cin == 0x7) {
                    data.forEach { sysex.write(it.toInt() and 255) }
                    if (cin in 0x5..0x7) { dispatchMidi(l.device.deviceName, sysex.toByteArray()); sysex.reset() }
                } else dispatchMidi(l.device.deviceName, data)
                p += 4
            }
        }
    }

    private fun dispatchMidi(name: String, bytes: ByteArray) {
        val json = JSONArray()
        bytes.forEach { json.put(it.toInt() and 255) }
        runOnUiThread { if (::web.isInitialized) web.evaluateJavascript("window.onUsbMidiMessage && window.onUsbMidiMessage(${JSONObject.quote(name)}, $json)", null) }
    }

    private fun toUsbMidiPackets(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        var inSysex = false
        while (i < data.size) {
            val status = data[i].toInt() and 255
            if (status == 0xF0) inSysex = true
            if (inSysex) {
                var end = -1
                for (j in i until data.size) if ((data[j].toInt() and 255) == 0xF7) { end = j; break }
                val take = minOf(3, if (end >= 0) end - i + 1 else data.size - i)
                val ending = end >= i && end < i + take
                val cin = if (!ending) 0x4 else when (take) { 1 -> 0x5; 2 -> 0x6; else -> 0x7 }
                out.write(cin)
                for (j in 0 until 3) out.write(if (j < take) data[i+j].toInt() and 255 else 0)
                i += take
                if (ending) inSysex = false
            } else {
                val len = when (status) { in 0x80..0xBF, in 0xE0..0xEF -> 3; in 0xC0..0xDF, 0xF1,0xF3 -> 2; 0xF2 -> 3; else -> 1 }
                val take = minOf(len, data.size - i)
                val cin = when (status) {
                    in 0x80..0x8F -> 0x8; in 0x90..0x9F -> 0x9; in 0xA0..0xAF -> 0xA
                    in 0xB0..0xBF -> 0xB; in 0xC0..0xCF -> 0xC; in 0xD0..0xDF -> 0xD
                    in 0xE0..0xEF -> 0xE; 0xF1,0xF3 -> 0x2; 0xF2 -> 0x3; else -> 0xF
                }
                out.write(cin); for (j in 0 until 3) out.write(if (j < take) data[i+j].toInt() and 255 else 0)
                i += take
            }
        }
        return out.toByteArray()
    }
    override fun onDestroy() {
        links.keys.toList().forEach { closeDevice(it) }
        try { unregisterReceiver(permissionReceiver) } catch (_: Exception) {}
        web.destroy()
        super.onDestroy()
    }
}
