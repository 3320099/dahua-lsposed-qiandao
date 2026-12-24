package com.example.dhhook

import android.app.Application
import android.content.Context
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * LSPosed 模块入口类，类名需与 assets/xposed_init 保持一致。
 */
class MainHook : IXposedHookLoadPackage {

    private val targetPkg = "com.bocai.dahuatech"
    private val tag = "DHHook"

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != targetPkg) return

        XposedBridge.log("$tag -> loaded: ${lpparam.packageName}")

        try {
            hookApplication(lpparam)
            // TODO 签到逻辑就位后在这里调用：hookSignIn(lpparam)
        } catch (t: Throwable) {
            // 避免 Hook 异常导致目标 App 崩溃
            XposedBridge.log("$tag -> hook failed: ${t.message}")
        }
    }

    /** Hook Application.onCreate，可拿到 Context 与 ClassLoader（加固 App 可用 context.classLoader） */
    private fun hookApplication(lpparam: XC_LoadPackage.LoadPackageParam) {
        XposedHelpers.findAndHookMethod(
            Application::class.java,
            "onCreate",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val context = param.thisObject as Context
                    XposedBridge.log("$tag -> Application.onCreate: ${context.packageName}")
                    // TODO 可在此处触发签到或继续 Hook 业务类
                }
            }
        )
    }

    /** 示例：Hook 目标 App 的指定类与方法；拿到真实方法签名后取消注释并填写 */
    @Suppress("unused")
    private fun hookSignIn(lpparam: XC_LoadPackage.LoadPackageParam) {
        XposedHelpers.findAndHookMethod(
            "com.bocai.dahuatech.SomeSignInClass",
            lpparam.classLoader,
            "someSignInMethod",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    XposedBridge.log("$tag -> before signIn, args=${param.args.contentToString()}")
                }

                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    XposedBridge.log("$tag -> after signIn, result=${param.result}")
                }
            }
        )
    }
}
