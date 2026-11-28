package com.tarjuman.overlay

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.android.material.button.MaterialButtonToggleGroup
import com.tarjuman.overlay.dict.Dict
import com.tarjuman.overlay.dict.DictionaryDb
import com.tarjuman.overlay.dict.DictionaryManager
import com.tarjuman.overlay.dict.DictionarySetupWorker
import com.tarjuman.overlay.dict.Segmenter
import com.tarjuman.overlay.dict.Taobao
import com.tarjuman.overlay.service.TranslatorAccessibilityService
import com.tarjuman.overlay.translate.TranslationEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat

class MainActivity : AppCompatActivity() {

    private lateinit var tvReady: TextView
    private lateinit var tvService: TextView
    private lateinit var tvRestricted: TextView
    private lateinit var btnEnableService: Button
    private lateinit var btnAppInfo: Button
    private lateinit var tvDict: TextView
    private lateinit var btnDownload: Button
    private lateinit var tvProgress: TextView
    private lateinit var progress: ProgressBar
    private lateinit var btnCancel: Button
    private lateinit var cbMerge: CheckBox
    private lateinit var tvTest: TextView

    private val db by lazy { DictionaryDb.get(this) }
    private var testEngine: TranslationEngine? = null
    private val nf = NumberFormat.getIntegerInstance()

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startSetup(uri)
        }
    }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        Fonts.applyTo(findViewById(android.R.id.content))
        supportActionBar?.subtitle = "الإصدار ${appVersion()}"

        tvReady = findViewById(R.id.tvReady)
        tvService = findViewById(R.id.tvService)
        tvRestricted = findViewById(R.id.tvRestricted)
        btnEnableService = findViewById(R.id.btnEnableService)
        btnAppInfo = findViewById(R.id.btnAppInfo)
        tvDict = findViewById(R.id.tvDict)
        btnDownload = findViewById(R.id.btnDownload)
        tvProgress = findViewById(R.id.tvProgress)
        progress = findViewById(R.id.progress)
        btnCancel = findViewById(R.id.btnCancel)
        cbMerge = findViewById(R.id.cbMerge)
        tvTest = findViewById(R.id.tvTest)

        btnEnableService.setOnClickListener { openServiceToggle() }
        btnAppInfo.setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
        btnDownload.setOnClickListener { startSetup(null) }
        findViewById<Button>(R.id.btnImport).setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        btnCancel.setOnClickListener { DictionarySetupWorker.cancel(this) }
        findViewById<Button>(R.id.btnOpenTaobao).setOnClickListener { openTaobao() }
        findViewById<Button>(R.id.btnTest).setOnClickListener { runTest() }

        setupLanguage()
        setupSettings()

        val wm = WorkManager.getInstance(this)
        wm.getWorkInfosForUniqueWorkLiveData(DictionarySetupWorker.UNIQUE)
            .observe(this) { infos -> onWork(infos.firstOrNull()) }

        // قاموس الكلمات مدمج داخل التطبيق: نجهّزه تلقائياً أول مرة (بدون تحميل نماذج)
        lifecycleScope.launch {
            val empty = withContext(Dispatchers.IO) { db.entryCount() == 0L }
            val running = withContext(Dispatchers.IO) {
                runCatching {
                    wm.getWorkInfosForUniqueWork(DictionarySetupWorker.UNIQUE).get()
                        .any { !it.state.isFinished }
                }.getOrDefault(false)
            }
            if (empty && !running) DictionarySetupWorker.enqueue(this@MainActivity, false, null, models = false)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        testEngine?.close()
        super.onDestroy()
    }

    // ───────────────────────── تفعيل الخدمة مباشرة ─────────────────────────

    /**
     * يفتح صفحة TaoTranslate نفسها داخل إمكانية الوصول (مفتاح التشغيل مباشرة).
     * يعمل على سامسونج وأغلب أجهزة أندرويد 11+؛ وإذا ما توفّرت نفتح القائمة مع تمييز التطبيق.
     */
    private fun openServiceToggle() {
        val cn = ComponentName(this, TranslatorAccessibilityService::class.java).flattenToString()
        val direct = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
            .putExtra(Intent.EXTRA_COMPONENT_NAME, cn)
        val highlighted = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .putExtra(":settings:fragment_args_key", cn)
            .putExtra(":settings:show_fragment_args", Bundle().apply {
                putString(":settings:fragment_args_key", cn)
            })
        val plain = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

        for ((intent, hint) in listOf(
            direct to "شغّل مفتاح TaoTranslate ثم اضغط «سماح»",
            highlighted to "اضغط «التطبيقات المثبتة» ثم TaoTranslate وشغّله",
            plain to "اضغط «التطبيقات المثبتة» ثم TaoTranslate وشغّله"
        )) {
            try {
                startActivity(intent)
                Toast.makeText(this, hint, Toast.LENGTH_LONG).show()
                return
            } catch (_: Exception) {
                // نجرّب الطريقة التالية
            }
        }
    }

    private fun isServiceEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val me = ComponentName(this, TranslatorAccessibilityService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun appVersion(): String =
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"

    private fun openTaobao() {
        if (!isServiceEnabled()) {
            Toast.makeText(this, "فعّل الخدمة أولاً", Toast.LENGTH_LONG).show()
            return
        }
        val launch = packageManager.getLaunchIntentForPackage(Taobao.TAOBAO_PACKAGE)
        if (launch != null) {
            startActivity(launch)
        } else {
            Toast.makeText(this, "تطبيق تاوباو غير مثبت", Toast.LENGTH_LONG).show()
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${Taobao.TAOBAO_PACKAGE}")))
            }
        }
    }

    // ───────────────────────── القواميس ─────────────────────────

    private fun startSetup(file: Uri?) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        DictionarySetupWorker.enqueue(this, cbMerge.isChecked, file)
    }

    private fun onWork(info: WorkInfo?) {
        if (info == null) return
        when (info.state) {
            WorkInfo.State.RUNNING, WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> {
                val stage = info.progress.getString(DictionarySetupWorker.KEY_STAGE) ?: "بانتظار البدء…"
                val pct = info.progress.getInt(DictionarySetupWorker.KEY_PCT, -1)
                progress.visibility = View.VISIBLE
                progress.isIndeterminate = pct <= 0
                if (pct > 0) progress.progress = pct
                tvProgress.text = stage
                btnCancel.visibility = View.VISIBLE
                btnDownload.isEnabled = false
            }
            WorkInfo.State.SUCCEEDED -> {
                endWork(info.outputData.getString(DictionarySetupWorker.KEY_STAGE) ?: "✓ تم تحميل القواميس")
            }
            WorkInfo.State.FAILED -> {
                val err = info.outputData.getString(DictionarySetupWorker.KEY_ERROR) ?: "خطأ غير معروف"
                endWork("✗ فشل: $err\nتأكد من الإنترنت وأعد المحاولة.")
            }
            WorkInfo.State.CANCELLED -> endWork("أُلغي التحميل")
        }
    }

    private fun endWork(msg: String) {
        progress.visibility = View.GONE
        btnCancel.visibility = View.GONE
        btnDownload.isEnabled = true
        tvProgress.text = msg
        refreshStatus()
    }

    // ───────────────────────── الحالة ─────────────────────────

    private fun refreshStatus() {
        val serviceOn = isServiceEnabled()
        tvService.text = if (serviceOn) "✅ الخدمة مفعّلة – الفقاعة 译 تظهر فوق التطبيقات"
        else "⭕ الخدمة غير مفعّلة"
        btnEnableService.text = if (serviceOn) "إعدادات الخدمة" else "تفعيل الخدمة"
        tvRestricted.visibility = if (serviceOn) View.GONE else View.VISIBLE
        btnAppInfo.visibility = if (serviceOn) View.GONE else View.VISIBLE

        lifecycleScope.launch {
            val needAr = Prefs.wantArabic(this@MainActivity)
            val modelsOk = runCatching { DictionaryManager.modelsReady(needAr) }.getOrDefault(false)
            val (count, merged) = withContext(Dispatchers.IO) { db.entryCount() to db.mergedCount() }
            val offline = Prefs.offlineOnly(this@MainActivity)
            tvDict.text = buildString {
                if (!offline) append("✅ الترجمة أونلاين (Google) – جاهزة بدون تحميل\n")
                append(if (modelsOk) "✅" else "⭕")
                append(" الترجمة بدون إنترنت")
                append(if (modelsOk) " – محمّلة\n" else if (offline) " – مطلوبة لوضع بدون إنترنت\n" else " – اختيارية\n")
                append(if (count > 0) "✅" else "⏳")
                append(" قاموس معاني الكلمات الصيني")
                append(if (count > 0) " – ${nf.format(count)} كلمة" else " – يتجهّز…")
                if (count > 0 && merged > 0) append("\n     العربي المدموج: ${nf.format(merged)}")
            }
            btnDownload.text = if (modelsOk) "إعادة تحميل الترجمة بدون إنترنت" else "تحميل الترجمة بدون إنترنت (اختياري)"

            val canTranslate = !offline || modelsOk
            tvReady.text = when {
                canTranslate && serviceOn ->
                    "✅ جاهز! افتح تاوباو واضغط الفقاعة 译 مرة وحدة: تتحول الصفحة للعربي وتتحدث تلقائياً مع التمرير.\nضغطة ثانية توقفها • ضغطة مطوّلة = الخيارات."
                !serviceOn -> "باقي خطوة وحدة: فعّل الخدمة تحت."
                else -> "وضع «بدون إنترنت» مفعّل: حمّل الترجمة بدون إنترنت، أو ألغِ الوضع."
            }
        }
    }

    // ───────────────────────── اللغة والإعدادات ─────────────────────────

    private fun setupLanguage() {
        val group = findViewById<MaterialButtonToggleGroup>(R.id.toggleLang)
        group.check(
            when (Prefs.lang(this)) {
                Prefs.Lang.AR -> R.id.btnLangAr
                Prefs.Lang.EN -> R.id.btnLangEn
                Prefs.Lang.BOTH -> R.id.btnLangBoth
            }
        )
        val cbOffline = findViewById<CheckBox>(R.id.cbOffline)
        cbOffline.isChecked = Prefs.offlineOnly(this)
        cbOffline.setOnCheckedChangeListener { _, v ->
            Prefs.setOfflineOnly(this, v)
            refreshStatus()
        }

        group.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            Prefs.setLang(
                this,
                when (id) {
                    R.id.btnLangEn -> Prefs.Lang.EN
                    R.id.btnLangBoth -> Prefs.Lang.BOTH
                    else -> Prefs.Lang.AR
                }
            )
            refreshStatus()
        }
    }

    private fun setupSettings() {
        val rgSource = findViewById<RadioGroup>(R.id.rgSource)
        rgSource.check(
            when (Prefs.source(this)) {
                Prefs.Source.AUTO -> R.id.rbAuto
                Prefs.Source.TEXT -> R.id.rbText
                Prefs.Source.OCR -> R.id.rbOcr
            }
        )
        rgSource.setOnCheckedChangeListener { _, id ->
            Prefs.setSource(
                this,
                when (id) {
                    R.id.rbText -> Prefs.Source.TEXT
                    R.id.rbOcr -> Prefs.Source.OCR
                    else -> Prefs.Source.AUTO
                }
            )
        }

        val rgDisplay = findViewById<RadioGroup>(R.id.rgDisplay)
        rgDisplay.check(if (Prefs.inPlace(this)) R.id.rbInPlace else R.id.rbList)
        rgDisplay.setOnCheckedChangeListener { _, id -> Prefs.setInPlace(this, id == R.id.rbInPlace) }
    }

    // ───────────────────────── تجربة ─────────────────────────

    private fun runTest() {
        val text = findViewById<EditText>(R.id.etTest).text.toString().trim()
        if (text.isEmpty()) return
        lifecycleScope.launch {
            val eng = testEngine ?: TranslationEngine(this@MainActivity).also { testEngine = it }
            val wantAr = Prefs.wantArabic(this@MainActivity)
            val wantEn = Prefs.wantEnglish(this@MainActivity)
            if (!eng.isReady(wantAr)) {
                tvTest.text = "وضع «بدون إنترنت» مفعّل والنماذج غير محمّلة."
                return@launch
            }
            tvTest.text = "…"
            val r = eng.translate(text, wantAr)
            val sb = StringBuilder()
            if (wantAr) sb.append("🇸🇦 ").append(r.arabic).append('\n')
            if (wantEn) sb.append("🇬🇧 ").append(r.english).append('\n')
            r.error?.let { sb.append("⚠ ").append(it).append('\n') }
            val count = withContext(Dispatchers.IO) { db.entryCount() }
            if (count > 0) {
                val words = Dict.breakdown(text, db, Segmenter(db), eng, wantAr)
                if (words.isNotEmpty()) {
                    sb.append("\n— معاني الكلمات —\n")
                    for (w in words) {
                        sb.append(w.word).append("  ").append(w.pinyin).append('\n')
                        if (wantAr && w.arabic.isNotBlank()) sb.append("   ").append(w.arabic).append('\n')
                        if (wantEn && w.english.isNotBlank()) sb.append("   ").append(w.english).append('\n')
                    }
                }
            }
            tvTest.text = sb.trim()
            refreshStatus()
        }
    }
}
