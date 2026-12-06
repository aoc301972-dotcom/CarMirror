package com.carmirror.phone

/**
 * بروتوكول بسيط فوق TCP.
 * من الهاتف إلى السيارة: [نوع 1 بايت][طول 4 بايت][بيانات]
 * من السيارة إلى الهاتف: لمس = [10][حدث][x][y]  ، زر = [11][رقم الزر]
 */
object Protocol {
    const val PORT = 5000

    const val TYPE_CONFIG: Int = 1   // بيانات: عرض int + ارتفاع int
    const val TYPE_CSD: Int = 2      // إعدادات الترميز (SPS/PPS)
    const val TYPE_FRAME: Int = 3    // بيانات: علم الإطار المفتاحي 1 بايت + الإطار

    const val MSG_TOUCH: Int = 10    // حدث: 0 ضغط، 1 رفع، 2 تحريك. x,y بين 0 و 1
    const val MSG_KEY: Int = 11      // 1 رجوع، 2 الرئيسية، 3 التطبيقات الأخيرة

    /** أقصى طول لضلع الصورة. 1280 آمن لمعظم شاشات السيارات. */
    const val MAX_SIDE = 1280
    const val BITRATE = 6_000_000
    const val FPS = 30
}
