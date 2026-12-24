package com.example.dhhook

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Enumeration
import java.util.Locale

/**
 * LSPosed 模块入口类，类名需与 assets/xposed_init 保持一致。
 *
 * 两级排查模式（默认极简，避免一上来就触发加固反 Hook 检测）：
 *  - 默认：只写「模块已注入」日志，不 Hook 任何方法。
 *  - 开启完整 DEX 探测：在以下任一位置创建空文件 ENABLE_PROBE 后重启大华云商：
 *      /sdcard/log/ENABLE_PROBE
 *      /sdcard/Android/data/com.bocai.dahuatech/files/lsposed/ENABLE_PROBE
 *      /data/user/0/com.bocai.dahuatech/files/lsposed/ENABLE_PROBE
 *
 * 完整探测会从运行时 ClassLoader 枚举已加载 DEX 类，输出与签到/积分/任务相关的
 * 类名与方法签名，并记录打开过的 Activity，日志文件写向 /sdcard/log/。
 */
class MainHook : IXposedHookLoadPackage {

    private val targetPkg = "com.bocai.dahuatech"
    private val tag = "DHHook"

    // 类名/方法名关键词：用于筛选签到相关类
    private val keywords = listOf(
        "sign", "checkin", "check-in", "qiandao", "daka",
        "point", "score", "integral", "task", "reward", "daily", "attendance",
        "签到", "打卡", "积分", "任务"
    )
    private val highPriorityKeywords = listOf(
        "sign", "checkin", "qiandao", "daka", "签到", "打卡"
    )

    private val maxClasses = 400
    private val maxMethodsPerClass = 60

    private val logDirs = listOf(
        "/sdcard/log",
        "/sdcard/Android/data/$targetPkg/files/lsposed",
        "/data/user/0/$targetPkg/files/lsposed"
    )

    private fun dateTag(): String = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date())
    private fun nowTime(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault()).format(Date())

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != targetPkg) return

        DhLog.i("$tag -> loaded: ${lpparam.packageName}, pid=${Process.myPid()}, time=${nowTime()}")
        try {
            initLogFile()
            val probe = probeEnabled()
            DhLog.i("$tag -> 运行模式: ${if (probe) "完整 DEX 探测" else "极简注入自检（未启用探测）"}")
            if (!probe) {
                DhLog.i("$tag -> 若 App 能正常打开，请创建 /sdcard/log/ENABLE_PROBE 后重启 App 开启探测")
                return
            }
            DhLog.i("$tag -> classLoader=${lpparam.classLoader.javaClass.name}")
            hookApplication(lpparam)
            hookActivity()
        } catch (t: Throwable) {
            DhLog.e("$tag -> handleLoadPackage failed: ${t.javaClass.name}: ${t.message}")
            XposedBridge.log("$tag -> handleLoadPackage failed: ${t.message}")
        }
    }

    /** 检查开关文件是否存在 */
    private fun probeEnabled(): Boolean =
        logDirs.any { File(it, "ENABLE_PROBE").exists() }

    /** 选择可写的日志路径；同时维护带日期的归档文件和固定的 lsposed.log */
    private fun initLogFile() {
        val datedName = "lsposed_${dateTag()}.log"
        val tried = mutableListOf<String>()
        for (dir in logDirs) {
            try {
                val folder = File(dir)
                if (!folder.exists() && !folder.mkdirs()) {
                    tried.add("$dir (mkdirs false)")
                    continue
                }
                val probe = File(folder, ".dhhook_write_test")
                FileOutputStream(probe, false).use { it.write(0) }
                probe.delete()

                val dated = File(folder, datedName)
                val latest = File(folder, "lsposed.log")
                DhLog.setFile(dated)
                // 固定的 lsposed.log 也写一份，方便直接查看
                FileOutputStream(latest, false).use {
                    it.write("$tag -> 日志归档: ${dated.absolutePath}\n".toByteArray(Charsets.UTF_8))
                }
                DhLog.i("$tag -> 日志文件: ${dated.absolutePath} (同时写入 ${latest.absolutePath})")
                return
            } catch (t: Throwable) {
                tried.add("$dir (${t.javaClass.simpleName}: ${t.message})")
            }
        }
        XposedBridge.log("$tag -> 无法写入外部日志，候选路径: ${tried.joinToString("; ")}")
        DhLog.i("$tag -> 仅输出到 LSPosed 管理器日志")
    }

    /** Hook Application.onCreate，壳解密完成后延迟扫描 DEX */
    private fun hookApplication(lpparam: XC_LoadPackage.LoadPackageParam) {
        XposedHelpers.findAndHookMethod(
            Application::class.java,
            "onCreate",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val context = param.thisObject as Context
                    DhLog.i("$tag -> Application.onCreate: ${context.packageName}, loader=${context.classLoader.javaClass.name}")
                    // 延迟一点，等 360 壳完成 DEX 解密与 ClassLoader 替换
                    Handler(Looper.getMainLooper()).postDelayed({
                        try {
                            scanDexClasses(context.classLoader)
                        } catch (t: Throwable) {
                            DhLog.e("$tag -> scanDexClasses failed: ${t.javaClass.name}: ${t.message}")
                        }
                    }, 2500L)
                }
            }
        )
    }

    /** 记录打开过的页面，方便把「签到积分」界面对应到具体 Activity */
    private fun hookActivity() {
        XposedHelpers.findAndHookMethod(
            Activity::class.java,
            "onCreate",
            Bundle::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    try {
                        DhLog.i("$tag -> ACTIVITY: ${param.thisObject.javaClass.name}")
                    } catch (ignored: Throwable) {
                    }
                }
            }
        )
    }

    /** 反射读取 BaseDexClassLoader.pathList -> dexElements -> DexFile 并枚举类名 */
    private fun scanDexClasses(classLoader: ClassLoader) {
        val dexFiles = collectDexFiles(classLoader)
        DhLog.i("$tag -> 扫描开始: dexFiles=${dexFiles.size}, loader=${classLoader.javaClass.name}")

        val allClasses = LinkedHashSet<String>()
        for (dexFile in dexFiles) {
            try {
                val entries = dexFile.javaClass.getMethod("entries").invoke(dexFile) as Enumeration<*>
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement() as? String ?: continue
                    allClasses.add(name)
                }
            } catch (t: Throwable) {
                DhLog.e("$tag -> enumerate dex failed: ${t.javaClass.name}: ${t.message}")
            }
        }
        DhLog.i("$tag -> 类总数: ${allClasses.size}")

        val hits = allClasses.filter { name -> keywords.any { it.containsIgnoreCase(name) } }
        DhLog.i("$tag -> 关键词命中类数: ${hits.size}")

        // 高相关类（签到/打卡）优先输出
        val sorted = hits.sortedWith(
            compareByDescending<String> { name -> highPriorityKeywords.any { it.containsIgnoreCase(name) } }
                .thenBy { it }
        )

        var printedClasses = 0
        for (className in sorted) {
            if (printedClasses >= maxClasses) {
                DhLog.i("$tag -> 类数量超过上限($maxClasses)，已截断")
                break
            }
            printedClasses++
            val priority = if (highPriorityKeywords.any { it.containsIgnoreCase(className) }) "★★" else "  "
            DhLog.i("$tag -> $priority CLASS: $className")
            try {
                val clazz = Class.forName(className, false, classLoader)
                val methods = clazz.declaredMethods
                val limit = minOf(methods.size, maxMethodsPerClass)
                for (i in 0 until limit) {
                    DhLog.i("$tag ->       METHOD: ${signature(methods[i])}")
                }
                if (methods.size > limit) {
                    DhLog.i("$tag ->       ... 还有 ${methods.size - limit} 个方法未输出")
                }
            } catch (t: Throwable) {
                DhLog.i("$tag ->       (读取方法失败: ${t.javaClass.simpleName})")
            }
        }
        DhLog.i("$tag ===== 扫描结束 =====")
    }

    private fun collectDexFiles(classLoader: ClassLoader): List<Any> {
        val result = mutableListOf<Any>()
        var clazz: Class<*>? = classLoader.javaClass
        var pathList: Any? = null
        while (clazz != null && pathList == null) {
            pathList = findFieldOrNull(clazz, "pathList")?.let { runCatching { it.get(classLoader) }.getOrNull() }
            clazz = clazz.superclass
        }
        if (pathList == null) {
            DhLog.e("$tag -> 未找到 pathList 字段")
            return result
        }

        val elements = findFieldOrNull(pathList.javaClass, "dexElements")
            ?.let { runCatching { it.get(pathList) as? Array<*> }.getOrNull() }
        if (elements == null) {
            DhLog.e("$tag -> 未找到 dexElements 字段")
            return result
        }

        for (element in elements) {
            if (element == null) continue
            // Android 11+ 为 dexFiles 数组；旧版为单个 dexFile
            val arrayField = findFieldOrNull(element.javaClass, "dexFiles")
            val array = arrayField?.let { runCatching { it.get(element) as? Array<*> }.getOrNull() }
            if (array != null) {
                for (dex in array) if (dex != null) result.add(dex)
                continue
            }
            val singleField = findFieldOrNull(element.javaClass, "dexFile")
            val single = singleField?.let { runCatching { it.get(element) }.getOrNull() }
            if (single != null) result.add(single)
        }
        return result
    }

    private fun findFieldOrNull(clazz: Class<*>, name: String): Field? {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                val f = current.getDeclaredField(name)
                f.isAccessible = true
                return f
            } catch (ignored: NoSuchFieldException) {
                current = current.superclass
            }
        }
        return null
    }

    private fun signature(m: java.lang.reflect.Method): String {
        val mod = Modifier.toString(m.modifiers)
        val params = m.parameterTypes.joinToString(", ") { it.simpleName }
        return "$mod ${m.returnType.simpleName} ${m.name}($params)"
    }

    private fun String.containsIgnoreCase(keyword: String): Boolean =
        this.contains(keyword, ignoreCase = true)

    /** 同步写文件 + LSPosed 日志 */
    private object DhLog {
        @Volatile
        private var file: File? = null

        fun setFile(f: File) {
            file = f
        }

        @Synchronized
        fun i(msg: String) = write(msg)

        @Synchronized
        fun e(msg: String) = write("[ERROR] $msg")

        private fun write(msg: String) {
            XposedBridge.log(msg)
            val target = file ?: return
            try {
                FileOutputStream(target, true).use { it.write((msg + "\n").toByteArray(Charsets.UTF_8)) }
            } catch (ignored: Throwable) {
                file = null
            }
        }
    }
}
