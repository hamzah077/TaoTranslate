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

    private lateinit var tvService: TextView
    private lateinit var tvDict: TextView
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

        tvService = findViewById(R.id.tvService)
        tvDict = findViewById(R.id.tvDict)
        tvProgress = findViewById(R.id.tvProgress)
        progress = findViewById(R.id.progress)
        btnCancel = findViewById(R.id.btnCancel)
        cbMerge = findViewById(R.id.cbMerge)
        tvTest = findViewById(R.id.tvTest)

        findViewById<Button>(R.id.btnEnableService).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.btnAppInfo).setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
        findViewById<Button>(R.id.btnDownload).setOnClickListener { startSetup(null) }
        findViewById<Button>(R.id.btnImport).setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        btnCancel.setOnClickListener { DictionarySetupWorker.cancel(this) }

        findViewById<Button>(R.id.btnOpenTaobao).setOnClickListener { openTaobao() }

        setupSettings()
        findViewById<Button>(R.id.btnTest).setOnClickListener { runTest() }

        WorkManager.getInstance(this)
            .getWorkInfosForUniqueWorkLiveData(DictionarySetupWorker.UNIQUE)
            .observe(this) { infos -> onWork(infos.firstOrNull()) }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        testEngine?.close()
        super.onDestroy()
    }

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
                progress.isIndeterminate = pct < 0
                if (pct >= 0) progress.progress = pct
                tvProgress.text = stage
                btnCancel.visibility = View.VISIBLE
            }
            WorkInfo.State.SUCCEEDED -> {
                progress.visibility = View.GONE
                btnCancel.visibility = View.GONE
                tvProgress.text = "✓ تم تحميل ودمج القواميس"
                refreshStatus()
            }
            WorkInfo.State.FAILED -> {
                progress.visibility = View.GONE
                btnCancel.visibility = View.GONE
                val err = info.outputData.getString(DictionarySetupWorker.KEY_ERROR) ?: "خطأ غير معروف"
                tvProgress.text = "✗ فشل: $err\nتأكد من الإنترنت ثم أعد المحاولة، أو استورد ملف القاموس يدوياً."
                refreshStatus()
            }
            WorkInfo.State.CANCELLED -> {
                progress.visibility = View.GONE
                btnCancel.visibility = View.GONE
                tvProgress.text = "أُلغي التحميل"
                refreshStatus()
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

    private fun refreshStatus() {
        tvService.text = if (isServiceEnabled())
            "✓ الخدمة مفعّلة – الفقاعة 译 تظهر فوق التطبيقات"
        else
            "✗ الخدمة غير مفعّلة"

        lifecycleScope.launch {
            val modelsOk = runCatching { DictionaryManager.modelsReady() }.getOrDefault(false)
            val (count, merged) = withContext(Dispatchers.IO) { db.entryCount() to db.mergedCount() }
            tvDict.text = buildString {
                append(if (modelsOk) "✓" else "✗")
                append(" نماذج الترجمة (صيني / إنجليزي / عربي): ")
                append(if (modelsOk) "جاهزة" else "غير محمّلة")
                append('\n')
                append(if (count > 0) "✓" else "✗")
                append(" قاموس CC-CEDICT: ")
                append(if (count > 0) "${nf.format(count)} كلمة" else "غير محمّل")
                if (count > 0) {
                    append('\n')
                    append("• العربي المدموج في القاموس: ${nf.format(merged)} / ${nf.format(count)}")
                }
            }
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

        val cbEnglish = findViewById<CheckBox>(R.id.cbEnglish)
        cbEnglish.isChecked = Prefs.showEnglish(this)
        cbEnglish.setOnCheckedChangeListener { _, v -> Prefs.setShowEnglish(this, v) }
    }

    private fun openTaobao() {
        if (!isServiceEnabled()) {
            Toast.makeText(this, "فعّل خدمة «TaoTranslate» أولاً (القسم ١)", Toast.LENGTH_LONG).show()
            return
        }
        val launch = packageManager.getLaunchIntentForPackage(Taobao.TAOBAO_PACKAGE)
        if (launch != null) {
            startActivity(launch)
        } else {
            Toast.makeText(this, "تطبيق تاوباو غير مثبت – ثبّته من متجر التطبيقات", Toast.LENGTH_LONG).show()
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${Taobao.TAOBAO_PACKAGE}")))
            }
        }
    }

    private fun runTest() {
        val text = findViewById<EditText>(R.id.etTest).text.toString().trim()
        if (text.isEmpty()) return
        lifecycleScope.launch {
            val eng = testEngine ?: TranslationEngine().also { testEngine = it }
            if (!eng.isReady()) {
                tvTest.text = "حمّل القواميس أولاً (القسم ٢)."
                return@launch
            }
            tvTest.text = "…"
            val r = eng.translate(text)
            val sb = StringBuilder()
            sb.append("🇬🇧 ").append(r.english).append("\n\n")
            sb.append("🇸🇦 ").append(r.arabic)
            r.error?.let { sb.append("\n⚠ ").append(it) }
            val count = withContext(Dispatchers.IO) { db.entryCount() }
            if (count > 0) {
                val words = Dict.breakdown(text, db, Segmenter(db), eng)
                if (words.isNotEmpty()) {
                    sb.append("\n\n— معاني الكلمات —\n")
                    for (w in words) {
                        sb.append(w.word).append("  ").append(w.pinyin).append('\n')
                        if (w.english.isNotBlank()) sb.append("   ").append(w.english).append('\n')
                        if (w.arabic.isNotBlank()) sb.append("   ").append(w.arabic).append('\n')
                    }
                }
            }
            tvTest.text = sb
            refreshStatus()
        }
    }
}
