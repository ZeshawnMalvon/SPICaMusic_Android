package me.spica27.spicamusic.ui.adaptive

import android.content.res.Resources
import android.os.Build

/**
 * 车机 / 大屏的运行时判定，供界面缩放与效果降级共用。
 *
 * 一律用 [Resources.getSystem] 的原始 displayMetrics 判断，不能用 Activity 的
 * Resources —— AndroidAutoSize 会改写 Activity 的 density，拿被改过的值再折算
 * 一次 dp，会得出「屏幕变小了」的错误结论，形成自反馈。
 */
object CarMode {
    /**
     * 短边 >= 600dp 或物理短边 >= 6.5 英寸视为大屏，两个条件取或：
     * 只按 dp 会被厂商自定义的 density 骗过去（同一块屏设成 3.0 就只剩 480dp），
     * 只按英寸又会漏掉高 PPI 平板。手机两项都不满足，车机 / 平板至少命中一项。
     * 1440x1920 / 182PPI 竖屏车机：物理短边 7.9 英寸，按 density≈1.14 折算 1266dp。
     */
    val isLargeScreen: Boolean by lazy(LazyThreadSafetyMode.NONE) {
        val dm = Resources.getSystem().displayMetrics
        val shortPx = minOf(dm.widthPixels, dm.heightPixels)
        val shortDp = if (dm.density > 0f) shortPx.toFloat() / dm.density else 0f
        val shortInches =
            if (dm.xdpi > 0f && dm.ydpi > 0f) {
                minOf(dm.widthPixels.toFloat() / dm.xdpi, dm.heightPixels.toFloat() / dm.ydpi)
            } else {
                0f
            }
        shortDp >= 600f || shortInches >= 6.5f
    }

    /** RenderEffect 自 API 31 才有；Android 11（API 30）车机上毛玻璃无法实现。 */
    val supportsRenderEffect: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
}
