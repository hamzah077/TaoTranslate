package com.tarjuman.overlay.dict

import com.tarjuman.overlay.translate.TranslationEngine

/**
 * دعم خاص لتاوباو وتطبيقات التسوق الصينية:
 * - معرفة إن التطبيق المفتوح تطبيق تسوق (لتشغيل القراءة المزدوجة: نص + صور المنتجات)
 * - قاموس مصطلحات التسوق، لأن الترجمة الآلية تخطئ في الكلمات القصيرة (مثل 包邮 = شحن مجاني)
 * - أنماط جاهزة للأسعار والمبيعات (¥99، 月销1万+، 2000+人付款)
 */
object Taobao {

    const val TAOBAO_PACKAGE = "com.taobao.taobao"

    val SHOPPING_PACKAGES = setOf(
        TAOBAO_PACKAGE,          // تاوباو
        "com.taobao.litetao",    // تاوباو لايت
        "com.tmall.wireless",    // تيمول
        "com.alibaba.wireless",  // 1688
        "com.taobao.idlefish",   // شيانيو (مستعمل)
        "com.xunmeng.pinduoduo", // بيندودو
        "com.jingdong.app.mall"  // JD
    )

    fun isShoppingApp(pkg: String?): Boolean = pkg != null && pkg in SHOPPING_PACKAGES

    /** صيني ← (إنجليزي، عربي) */
    private val GLOSSARY: Map<String, Pair<String, String>> = mapOf(
        "包邮" to ("Free shipping" to "شحن مجاني"),
        "免运费" to ("Free shipping" to "شحن مجاني"),
        "加入购物车" to ("Add to cart" to "أضف إلى السلة"),
        "购物车" to ("Cart" to "سلة التسوق"),
        "立即购买" to ("Buy now" to "اشترِ الآن"),
        "领券购买" to ("Get coupon & buy" to "خذ الكوبون واشترِ"),
        "领券" to ("Get coupon" to "احصل على كوبون"),
        "优惠券" to ("Coupon" to "كوبون خصم"),
        "券后价" to ("After coupon" to "بعد الكوبون"),
        "券后" to ("After coupon" to "بعد الكوبون"),
        "到手价" to ("Final price" to "السعر النهائي"),
        "原价" to ("Original price" to "السعر الأصلي"),
        "折扣" to ("Discount" to "خصم"),
        "满减" to ("Spend & save" to "خصم عند حد شراء"),
        "店铺" to ("Store" to "المتجر"),
        "进店" to ("Visit store" to "ادخل المتجر"),
        "进入店铺" to ("Visit store" to "ادخل المتجر"),
        "关注" to ("Follow" to "متابعة"),
        "收藏" to ("Favorite" to "المفضلة"),
        "客服" to ("Customer service" to "خدمة العملاء"),
        "联系客服" to ("Contact seller" to "تواصل مع البائع"),
        "宝贝" to ("Item" to "المنتج"),
        "宝贝详情" to ("Item details" to "تفاصيل المنتج"),
        "详情" to ("Details" to "التفاصيل"),
        "评价" to ("Reviews" to "التقييمات"),
        "宝贝评价" to ("Item reviews" to "تقييمات المنتج"),
        "买家秀" to ("Buyer photos" to "صور المشترين"),
        "问大家" to ("Q&A" to "أسئلة وأجوبة"),
        "参数" to ("Specifications" to "المواصفات"),
        "规格" to ("Specs" to "المواصفات"),
        "选择" to ("Select" to "اختر"),
        "已选" to ("Selected" to "تم اختيار"),
        "颜色分类" to ("Color" to "اللون"),
        "颜色" to ("Color" to "اللون"),
        "尺码" to ("Size" to "المقاس"),
        "尺寸" to ("Size" to "الحجم"),
        "均码" to ("One size" to "مقاس موحد"),
        "数量" to ("Quantity" to "الكمية"),
        "库存" to ("Stock" to "المخزون"),
        "现货" to ("In stock" to "متوفر"),
        "缺货" to ("Out of stock" to "غير متوفر"),
        "已下架" to ("Unavailable" to "غير متاح"),
        "发货" to ("Shipping" to "الشحن"),
        "24小时内发货" to ("Ships within 24 hours" to "يُشحن خلال 24 ساعة"),
        "48小时内发货" to ("Ships within 48 hours" to "يُشحن خلال 48 ساعة"),
        "预售" to ("Pre-sale" to "طلب مسبق"),
        "运费" to ("Shipping fee" to "رسوم الشحن"),
        "运费险" to ("Return shipping insurance" to "تأمين شحن الإرجاع"),
        "退货包运费" to ("Free return shipping" to "شحن الإرجاع مجاني"),
        "七天无理由退货" to ("7-day no-reason returns" to "إرجاع خلال 7 أيام بدون سبب"),
        "7天无理由退货" to ("7-day no-reason returns" to "إرجاع خلال 7 أيام بدون سبب"),
        "正品保障" to ("Authenticity guaranteed" to "ضمان المنتج الأصلي"),
        "假一赔十" to ("10x refund if fake" to "تعويض 10 أضعاف إذا كان مقلداً"),
        "官方旗舰店" to ("Official flagship store" to "المتجر الرسمي"),
        "旗舰店" to ("Flagship store" to "المتجر الرئيسي"),
        "天猫" to ("Tmall" to "تيمول"),
        "淘宝" to ("Taobao" to "تاوباو"),
        "新品" to ("New arrival" to "منتج جديد"),
        "热卖" to ("Hot sale" to "الأكثر مبيعاً"),
        "销量" to ("Sales" to "المبيعات"),
        "综合" to ("Best match" to "الأنسب"),
        "价格" to ("Price" to "السعر"),
        "筛选" to ("Filter" to "تصفية"),
        "搜索" to ("Search" to "بحث"),
        "首页" to ("Home" to "الرئيسية"),
        "消息" to ("Messages" to "الرسائل"),
        "我的淘宝" to ("My Taobao" to "حسابي"),
        "我的" to ("Me" to "حسابي"),
        "订单" to ("Orders" to "الطلبات"),
        "我的订单" to ("My orders" to "طلباتي"),
        "待付款" to ("To pay" to "بانتظار الدفع"),
        "待发货" to ("To ship" to "بانتظار الشحن"),
        "待收货" to ("To receive" to "بانتظار الاستلام"),
        "待评价" to ("To review" to "بانتظار التقييم"),
        "退款/售后" to ("Refunds / After-sales" to "الاسترجاع وخدمة ما بعد البيع"),
        "确认收货" to ("Confirm receipt" to "تأكيد الاستلام"),
        "提交订单" to ("Submit order" to "تأكيد الطلب"),
        "收货地址" to ("Shipping address" to "عنوان الاستلام"),
        "确定" to ("OK" to "تأكيد"),
        "取消" to ("Cancel" to "إلغاء"),
        "分享" to ("Share" to "مشاركة"),
        "物流" to ("Logistics" to "الشحن والتتبع"),
        "查看物流" to ("Track shipment" to "تتبع الشحنة"),
        "猜你喜欢" to ("You may like" to "قد يعجبك"),
        "看相似" to ("Similar items" to "منتجات مشابهة"),
        "好评率" to ("Positive rating" to "نسبة التقييم الإيجابي"),
        "全部" to ("All" to "الكل"),
        "有图" to ("With photos" to "مع صور"),
        "追评" to ("Follow-up review" to "تقييم لاحق"),
        "默认" to ("Default" to "افتراضي"),
        "有货" to ("In stock" to "متوفر"),
        "无货" to ("Out of stock" to "غير متوفر"),
        "大图" to ("Large image" to "صورة كبيرة"),
        "大小" to ("Size" to "الحجم"),
        "近期热销" to ("Recent best seller" to "الأكثر مبيعاً مؤخراً"),
        "极速退款" to ("Fast refund" to "استرداد سريع"),
        "不支持7天无理由退货" to ("No 7-day no-reason returns" to "لا يدعم الإرجاع خلال 7 أيام بدون سبب"),
        "加入购物车并购买" to ("Add to cart & buy" to "أضف للسلة واشترِ"),
        "确认" to ("Confirm" to "تأكيد"),
        "完成" to ("Done" to "تم")
    )

    private val PUNCT = Regex("""[\s:：>›»〉、。,，!！]+""")
    private val PRICE = Regex("""^[¥￥]\s*([\d.,]+)\s*(起)?$""")
    private val MONTHLY = Regex("""^月销\s*([\d.,]+万?\+?)\s*(件|笔)?$""")
    private val SOLD = Regex("""^已售\s*([\d.,]+万?\+?)\s*(件)?$""")
    private val PAID = Regex("""^([\d.,]+万?\+?)\s*人付款$""")
    private val RECEIVED = Regex("""^([\d.,]+万?\+?)\s*人收货$""")
    private val DELIVERY = Regex("""^预计\s*(\d{1,2})月(\d{1,2})日\s*(送达|发货)$""")
    private val REVIEWS = Regex("""^评价\s*[(（]?\s*([\d.,]+万?\+?)\s*[)）]?$""")

    /** ترجمة جاهزة إن وُجدت، وإلا null فيُترك النص لنموذج الترجمة */
    fun lookup(text: String): TranslationEngine.Result? {
        val key = text.replace(PUNCT, "")
        if (key.isEmpty()) return null
        GLOSSARY[key]?.let { (en, ar) -> return TranslationEngine.Result(text, en, ar) }

        PRICE.matchEntire(key)?.let { m ->
            val n = m.groupValues[1]
            val from = m.groupValues[2].isNotEmpty()
            return TranslationEngine.Result(
                text,
                "¥$n" + if (from) " and up" else "",
                (if (from) "من " else "") + "$n يوان"
            )
        }
        MONTHLY.matchEntire(key)?.let { m ->
            val n = number(m.groupValues[1])
            return TranslationEngine.Result(text, "$n sold this month", "مبيعات الشهر: $n")
        }
        SOLD.matchEntire(key)?.let { m ->
            val n = number(m.groupValues[1])
            return TranslationEngine.Result(text, "$n sold", "تم بيع $n")
        }
        PAID.matchEntire(key)?.let { m ->
            val n = number(m.groupValues[1])
            return TranslationEngine.Result(text, "$n people paid", "$n شخص اشتروا")
        }
        RECEIVED.matchEntire(key)?.let { m ->
            val n = number(m.groupValues[1])
            return TranslationEngine.Result(text, "$n people received it", "$n شخص استلموه")
        }
        DELIVERY.matchEntire(key)?.let { m ->
            val mon = m.groupValues[1].toInt()
            val day = m.groupValues[2]
            val ship = m.groupValues[3] == "发货"
            val enM = listOf("", "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec").getOrElse(mon) { "$mon" }
            val arM = listOf("", "يناير", "فبراير", "مارس", "أبريل", "مايو", "يونيو", "يوليو", "أغسطس", "سبتمبر", "أكتوبر", "نوفمبر", "ديسمبر").getOrElse(mon) { "$mon" }
            return TranslationEngine.Result(
                text,
                (if (ship) "Ships by " else "Arrives by ") + "$enM $day",
                (if (ship) "الشحن المتوقع " else "التوصيل المتوقع ") + "$day $arM"
            )
        }
        REVIEWS.matchEntire(key)?.let { m ->
            val n = number(m.groupValues[1])
            return TranslationEngine.Result(text, "Reviews ($n)", "التقييمات ($n)")
        }
        return null
    }

    /** "1.2万+" ← "12,000+" */
    private fun number(s: String): String {
        val plus = s.endsWith("+")
        val core = s.removeSuffix("+")
        val out = if (core.endsWith("万")) {
            val v = core.removeSuffix("万").replace(",", "").toDoubleOrNull()
            if (v != null) "%,d".format((v * 10_000).toLong()) else core
        } else core
        return out + if (plus) "+" else ""
    }
}
