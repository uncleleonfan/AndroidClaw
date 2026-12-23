package com.androidclaw.execution.app

/** 内置品牌/系统应用别名（非用户配置），随应用发布并可由社区增补；命中后仍需校验本机是否安装。 */
data class AppAlias(
    val name: String,
    val packageName: String,
    val keywords: List<String>,
    /** 同一应用在不同 ROM / 品牌下的常见包名，按优先级匹配本机已安装项。 */
    val candidatePackages: List<String> = listOf(packageName),
)

object BuiltinAppAliases {
    val entries: List<AppAlias> = listOf(
        AppAlias("时钟", "com.google.android.deskclock", listOf("时钟", "闹钟", "clock", "alarm", "deskclock"),
            candidatePackages = listOf(
                "com.google.android.deskclock",
                "com.android.deskclock",
                "com.samsung.android.deskclock",
                "com.huawei.deskclock",
                "com.miui.clock",
                "com.coloros.alarmclock",
            )),
        AppAlias("日历", "com.google.android.calendar", listOf("日历", "calendar"),
            candidatePackages = listOf("com.google.android.calendar", "com.android.calendar", "com.samsung.android.calendar")),
        AppAlias("相机", "com.android.camera2", listOf("相机", "拍照", "camera"),
            candidatePackages = listOf("com.android.camera2", "com.google.android.GoogleCamera", "com.huawei.camera")),
        AppAlias("设置", "com.android.settings", listOf("设置", "settings")),
        AppAlias("电话", "com.google.android.dialer", listOf("电话", "拨号", "phone", "dialer"),
            candidatePackages = listOf("com.google.android.dialer", "com.android.dialer", "com.android.contacts")),
        AppAlias("信息", "com.google.android.apps.messaging", listOf("信息", "短信", "messages", "sms"),
            candidatePackages = listOf("com.google.android.apps.messaging", "com.android.messaging", "com.android.mms")),
        AppAlias("计算器", "com.google.android.calculator", listOf("计算器", "calculator"),
            candidatePackages = listOf("com.google.android.calculator", "com.android.calculator2", "com.miui.calculator")),
        AppAlias("美团", "com.sankuai.meituan", listOf("美团", "美团网", "美团点餐", "meituan", "mt")),
        AppAlias("美团外卖", "com.sankuai.meituan.takeout", listOf("美团外卖", "美团外卖app", "meituan takeout")),
        AppAlias("微信", "com.tencent.mm", listOf("微信", "wechat", "weixin", "wx")),
        AppAlias("抖音", "com.ss.android.ugc.aweme", listOf("抖音", "douyin", "dy", "tiktok")),
        AppAlias("小红书", "com.xingin.xhs", listOf("小红书", "xhs", "red")),
        AppAlias("淘宝", "com.taobao.taobao", listOf("淘宝", "taobao", "tb")),
        AppAlias("支付宝", "com.eg.android.AlipayGphone", listOf("支付宝", "alipay", "zfb")),
        AppAlias("京东", "com.jingdong.app.mall", listOf("京东", "jd")),
        AppAlias("饿了么", "com.ele.me.ingot", listOf("饿了么", "eleme", "elm")),
        AppAlias("瑞幸咖啡", "com.luckincoffee", listOf("瑞幸", "瑞幸咖啡", "luckin", "小蓝杯")),
        AppAlias("星巴克", "com.starbucks.cn", listOf("星巴克", "starbucks")),
        AppAlias("QQ", "com.tencent.mobileqq", listOf("QQ", "qq")),
        AppAlias("哔哩哔哩", "tv.danmaku.bili", listOf("哔哩哔哩", "B站", "b站", "bilibili")),
        AppAlias("高德地图", "com.autonavi.minimap", listOf("高德", "高德地图", "amap", "maps")),
        AppAlias("网易云音乐", "com.netease.cloudmusic", listOf("网易云", "网易云音乐", "cloudmusic")),
        AppAlias("QQ音乐", "com.tencent.qqmusic", listOf("QQ音乐", "qq音乐")),
        AppAlias("知乎", "com.zhihu.android", listOf("知乎", "zhihu")),
        AppAlias("滴滴出行", "com.xiaojukeji.didi", listOf("滴滴", "滴滴出行", "didi")),
        AppAlias("携程", "ctrip.android.view", listOf("携程", "ctrip")),
        AppAlias("12306", "com.MobileTicket", listOf("12306", "铁路12306")),
        AppAlias("Spotify", "com.spotify.music", listOf("spotify")),
        AppAlias("Gmail", "com.google.android.gm", listOf("gmail")),
        AppAlias("Chrome", "com.android.chrome", listOf("chrome", "browser"),
            candidatePackages = listOf("com.android.chrome", "com.google.android.apps.chrome")),
    )
}
