package com.mowazze3.data.root

import android.content.Context
import android.net.wifi.SoftApConfiguration
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.ResultReceiver
import android.system.Os
import android.util.Base64
import com.mowazze3.data.HiddenApi
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

private const val TETHERING_WIFI = 0
private const val CONNECTIVITY_SCOPE_GLOBAL = 1
private const val SHELL_UID = 2000
private const val SHELL_PACKAGE = "com.android.shell"
private const val SYSTEM_PACKAGE = "android"
private const val LISTENER_DESCRIPTOR = "android.net.IIntResultListener"

/**
 * Executed in a privileged process via:
 * `CLASSPATH=<apkPath> /system/bin/app_process /system/bin com.mowazze3.data.root.RootTetherHelper [--as-shell] <start|stop|read>`
 */
object RootTetherHelper {
    @JvmStatic
    fun main(args: Array<String>) {
        var asShell = false
        var action = "start"
        args.forEach { arg ->
            if (arg == "--as-shell") asShell = true else action = arg
        }

        if (asShell && Process.myUid() == 0) {
            runCatching {
                Os.setgid(SHELL_UID)
                Os.setuid(SHELL_UID)
            }
        }

        runCatching { Looper.prepareMainLooper() }
        runCatching { HiddenApi.allowAll() }

        val callerPkg = if (Process.myUid() == SHELL_UID) SHELL_PACKAGE else SYSTEM_PACKAGE

        try {
            when (action) {
                "start" -> {
                    val code = callTethering(start = true, callerPkg = callerPkg)
                    println("RESULT=$code")
                }
                "stop" -> {
                    val code = callTethering(start = false, callerPkg = callerPkg)
                    println("RESULT=$code")
                }
                "read" -> {
                    val config = readSoftApConfig()
                    if (config != null) {
                        val ssidB64 = Base64.encodeToString(config.first.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                        val passB64 = Base64.encodeToString(config.second.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                        println("CONFIG=$ssidB64\t$passB64")
                    } else {
                        println("CONFIG_NULL")
                    }
                }
                else -> {
                    System.err.println("Unknown action: $action")
                    exitProcess(2)
                }
            }
            exitProcess(0)
        } catch (t: Throwable) {
            t.printStackTrace()
            exitProcess(1)
        }
    }

    private fun getService(name: String): IBinder {
        return Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, name) as IBinder
    }

    private fun aidl(interfaceName: String, binder: IBinder): Any =
        Class.forName("$interfaceName\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!

    private fun callTethering(start: Boolean, callerPkg: String): Int {
        val latch = CountDownLatch(1)
        val resultCode = AtomicInteger(-1)

        if (Build.VERSION.SDK_INT >= 30) {
            val connector = aidl("android.net.ITetheringConnector", getService("tethering"))
            val methodName = if (start) "startTethering" else "stopTethering"
            val method = connector.javaClass.methods.first { it.name == methodName }
            val listener = resultListener { code ->
                resultCode.set(code)
                latch.countDown()
            }
            var firstString = true
            val args = method.parameterTypes.map { type ->
                when {
                    type == Int::class.javaPrimitiveType -> TETHERING_WIFI
                    type == String::class.java -> if (firstString) callerPkg.also { firstString = false } else null
                    type.name == "android.net.TetheringRequestParcel" -> requestParcel(type)
                    type.name == LISTENER_DESCRIPTOR -> listener
                    else -> null
                }
            }
            method.invoke(connector, *args.toTypedArray())
        } else {
            val cm = aidl("android.net.IConnectivityManager", getService(Context.CONNECTIVITY_SERVICE))
            val methodName = if (start) "startTethering" else "stopTethering"
            val method = cm.javaClass.methods.first { it.name == methodName }
            val receiver = object : ResultReceiver(null) {
                override fun onReceiveResult(code: Int, resultData: Bundle?) {
                    resultCode.set(code)
                    latch.countDown()
                }
            }
            val args = method.parameterTypes.map { type ->
                when (type) {
                    Int::class.javaPrimitiveType -> TETHERING_WIFI
                    Boolean::class.javaPrimitiveType -> false
                    String::class.java -> callerPkg
                    ResultReceiver::class.java -> receiver
                    else -> null
                }
            }
            method.invoke(cm, *args.toTypedArray())
        }

        return if (latch.await(12, TimeUnit.SECONDS)) resultCode.get() else 0
    }

    private fun requestParcel(type: Class<*>): Any {
        val parcel = type.getConstructor().newInstance()
        type.getField("tetheringType").setInt(parcel, TETHERING_WIFI)
        runCatching { type.getField("connectivityScope").setInt(parcel, CONNECTIVITY_SCOPE_GLOBAL) }
        return parcel
    }

    private fun resultListener(onResult: (Int) -> Unit): Any {
        val binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == FIRST_CALL_TRANSACTION) {
                    data.enforceInterface(LISTENER_DESCRIPTOR)
                    onResult(data.readInt())
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        val type = Class.forName(LISTENER_DESCRIPTOR)
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "onResult" -> {
                    onResult(args[0] as Int)
                    null
                }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "RootTetherResultListener"
                else -> null
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun readSoftApConfig(): Pair<String, String>? {
        val wifi = aidl("android.net.wifi.IWifiManager", getService(Context.WIFI_SERVICE))
        return if (Build.VERSION.SDK_INT >= 30) {
            val config = wifi.javaClass.getMethod("getSoftApConfiguration").invoke(wifi) as? SoftApConfiguration
                ?: return null
            val ssid = config.ssid ?: return null
            ssid to config.passphrase.orEmpty()
        } else {
            val config = wifi.javaClass.getMethod("getWifiApConfiguration").invoke(wifi)
                as? android.net.wifi.WifiConfiguration ?: return null
            val ssid = config.SSID ?: return null
            ssid to config.preSharedKey.orEmpty()
        }
    }
}
