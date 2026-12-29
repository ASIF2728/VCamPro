package com.vcampro.hook

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * Entry point, injected by LSPosed into whatever apps are in the module's scope.
 *
 * The strategy is intentionally narrow: never create a camera, never replace the
 * vendor camera implementation, never touch a kernel device. Instead the host app
 * opens its own camera as usual, and this module draws the virtual feed into the
 * surface the app already handed to its camera stack. That works on every chipset
 * because it only uses public Android APIs that the app itself calls.
 *
 * Scope is LSPosed's: only the packages the user ticks get the module at all, so
 * nothing here runs in apps the user did not choose.
 *
 * Every hook is wrapped in runCatching. A module that throws inside a camera app
 * is worse than a module that does nothing.
 */
class HookEntry : IXposedHookLoadPackage {

    companion object {
        const val TAG = "VCamHook"

        fun log(m: String) = runCatching { XposedBridge.log("$TAG: $m") }.getOrDefault(Unit)
    }

    override fun handleLoadPackage(lp: XC_LoadPackage.LoadPackageParam) {
        // Never hook ourselves: the controller reads its own prefs normally.
        if (lp.packageName == "com.vcampro") return
        if (lp.processName != lp.packageName) return
        if (!(lp.appInfo?.applicationInfo?.hasCode ?: false)) return

        log("loading into ${lp.packageName}")

        runCatching { FeedClient.start() }.onFailure { log("feed client: ${it.message}") }

        runCatching { hookSurfaceTexture() }
            .onFailure { log("SurfaceTexture hook: ${it.message}") }

        runCatching { hookPreviewTexture() }
            .onFailure { log("setPreviewTexture hook: ${it.message}") }

        runCatching { hookSurfaceHolder() }
            .onFailure { log("setPreviewDisplay hook: ${it.message}") }
    }

    /**
     * Any SurfaceTexture the app creates for a camera becomes our render target.
     *
     * This is the widest useful net: preview, recording, video calls and image
     * analysis all ultimately pull from a SurfaceTexture, and the app's own GL
     * context is bound to the one it made — so we must render into THAT texture
     * rather than creating a second one, or the app displays nothing.
     */
    private fun hookSurfaceTexture() {
        // The single-arg constructor is what camera preview code uses.
        XposedHelpers.findAndHookConstructor(
            android.graphics.SurfaceTexture::class.java,
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val st = param.thisObject as? android.graphics.SurfaceTexture ?: return
                    if (!FeedClient.hasFrames()) return
                    runCatching { Renderer.attach(st) }
                }
            }
        )
    }

    /** Camera1: the app hands us the texture it will read preview from. */
    private fun hookPreviewTexture() {
        XposedHelpers.findAndHookMethod(
            "android.hardware.Camera",
            "setPreviewTexture",
            android.graphics.SurfaceTexture::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val st = param.args?.getOrNull(0) as? android.graphics.SurfaceTexture
                        ?: return
                    runCatching { Renderer.attach(st) }
                }
            }
        )
    }

    /** Camera1 on older paths: an app-owned Surface from a SurfaceHolder. */
    private fun hookSurfaceHolder() {
        XposedHelpers.findAndHookMethod(
            "android.hardware.Camera",
            "setPreviewDisplay",
            android.view.SurfaceHolder::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val holder = param.args?.getOrNull(0) as? android.view.SurfaceHolder
                        ?: return
                    val surface = runCatching { holder.surface }.getOrNull() ?: return
                    if (!surface.isValid) return
                    runCatching { Renderer.attach(surface) }
                }
            }
        )
    }
}
