package com.cyclingloop.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.provider.MediaStore
import android.provider.Settings
import android.view.WindowManager
import android.webkit.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.PhoneAuthCredential
import com.google.firebase.auth.PhoneAuthOptions
import com.google.firebase.auth.PhoneAuthProvider
import com.google.firebase.FirebaseException
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import android.app.Notification
import android.app.Service
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.IBinder

class MainActivity : AppCompatActivity() {

    private fun cleanDisplayName(raw: String, fallback: String = "دراج"): String {
        val cleaned = raw.replace("<", "").replace(">", "").trim()
        return if (cleaned.isEmpty()) fallback else cleaned.take(40)
    }

    private fun isAllowedUpdateApkUrl(rawUrl: String): Boolean {
        return try {
            val u = Uri.parse(rawUrl.trim())
            val schemeOk = u.scheme.equals("https", ignoreCase = true)
            val hostOk = u.host.equals("github.com", ignoreCase = true)
            val pathOk = (u.path ?: "").startsWith("/nfruk/cycling-loop-app/releases/download/")
            schemeOk && hostOk && pathOk && u.userInfo == null
        } catch (_: Exception) {
            false
        }
    }

    // v8.6.44 (125): first official release signed with the NEW signing key
    // (rotation completed; 8.6.43 was the old-key transition release carrying
    // the in-app announcement, removed in 8.6.44). SHA-256 fingerprint of the
    // current signing certificate (generated 2026-12-22), lowercase hex
    // without colons, kept as the expected signature. The transition branch
    // in installApk() is retained for any future update signed with a known
    // different key; any other unknown signature stays rejected.
    private val madarNewSigningCertSha256: String = "a54f8c5cbbd3e32dbf63c9720a08c98a6999e92fbab2bd21c84e39fa87c1e218"

    private fun isCurrentNonAnonymousUser(): com.google.firebase.auth.FirebaseUser? {
        val u = firebaseAuth.currentUser ?: return null
        return if (u.isAnonymous) null else u
    }

    private fun getPackageCertSha256(apkPath: String?): Set<String> {
        return try {
            val pm = packageManager
            val info = if (apkPath == null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
                }
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNING_CERTIFICATES)
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNATURES)
                }
            } ?: return emptySet()

            if (apkPath != null && info.packageName != packageName) return emptySet()

            val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val si = info.signingInfo ?: return emptySet()
                if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
            } else {
                @Suppress("DEPRECATION")
                info.signatures
            } ?: return emptySet()

            val md = MessageDigest.getInstance("SHA-256")
            sigs.map { sig ->
                md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
            }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    private lateinit var webView: WebView
    private lateinit var firebaseAnalytics: FirebaseAnalytics
    private val firestore by lazy { FirebaseFirestore.getInstance() }
    private val firebaseAuth by lazy { FirebaseAuth.getInstance() }
    private var storedVerificationId: String? = null
    private var pendingOtpPhone: String = ""
    private var ridersListener: ListenerRegistration? = null
    private var friendsListener: ListenerRegistration? = null
    private var invitesListener: ListenerRegistration? = null
    private var feedbackAdminListener: ListenerRegistration? = null
    private var isVerifiedOwner: Boolean = false
    private var isAppForeground: Boolean = false
    private var initialFeedbackSnapshotDone: Boolean = false
    private val knownFeedbackIds = mutableSetOf<String>()
    private var pendingOpenAdminFeedback: Boolean = false
    private var pendingHighlightRideId: String = ""
    private val ownerPrefs by lazy { getSharedPreferences("madar_owner_prefs", Context.MODE_PRIVATE) }
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null
    private var pendingGeoOrigin: String? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var isScanning = false
    private val mainHandler = Handler(Looper.getMainLooper())
    // v8.6.13: Native Android TextToSpeech engine (reliable Arabic guidance inside WebView)
    private var nativeTts: TextToSpeech? = null
    @Volatile private var ttsReady: Boolean = false
    @Volatile private var ttsHasArabic: Boolean = false
    @Volatile private var ttsInitError: String = ""
    // v8.6.22: Native MediaPlayer queue for recorded Arabic voice clips (bypasses WebView autoplay/gesture expiry & AudioTrack leaks)
    private var voicePlayer: MediaPlayer? = null
    private var voiceQueueGen: Long = 0L
    private var voiceQueueNames: MutableList<String> = mutableListOf()
    private var voiceWatchdogRunnable: Runnable? = null
    private var voiceFocusRequest: AudioFocusRequest? = null
    private var hasVoiceAudioFocus: Boolean = false
    private var lastUpdateCheckMs = 0L

    private val hrServiceUuid = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
    private val hrCharUuid = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
    private val cccDescUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val githubReleaseApi = "https://api.github.com/repos/nfruk/cycling-loop-app/releases/latest"

    private val locationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val granted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            pendingGeoCallback?.invoke(pendingGeoOrigin, granted, false)
            pendingGeoCallback = null
            pendingGeoOrigin = null
        }

    private val blePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val allGranted = permissions.values.all { it }
            if (allGranted) {
                startBleHeartRateScan()
            } else {
                notifyWatchStatus("يرجى منح صلاحية البلوتوث لربط الساعة", true)
            }
        }


    private fun ensureAuthSession(onReady: (String) -> Unit) {
        val cur = firebaseAuth.currentUser
        if (cur != null) {
            onReady(cur.uid)
            return
        }
        firebaseAuth.signInAnonymously()
            .addOnSuccessListener { res -> onReady(res.user?.uid ?: "") }
            .addOnFailureListener { onReady("") }
    }

    private fun normalizePhone(raw: String): String {
        val cleaned = raw.trim().replace(" ", "").replace("-", "")
        return when {
            cleaned.startsWith("+") -> cleaned
            cleaned.startsWith("05") && cleaned.length == 10 -> "+966" + cleaned.substring(1)
            cleaned.startsWith("5") && cleaned.length == 9 -> "+966" + cleaned
            cleaned.startsWith("00") -> "+" + cleaned.substring(2)
            else -> cleaned
        }
    }

    private fun initNativeTts() {
        try {
            nativeTts = TextToSpeech(applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    try {
                        val tts = nativeTts
                        val arSa = Locale("ar", "SA")
                        val arAny = Locale("ar")
                        val resSa = tts?.setLanguage(arSa) ?: TextToSpeech.LANG_NOT_SUPPORTED
                        if (resSa == TextToSpeech.LANG_AVAILABLE || resSa == TextToSpeech.LANG_COUNTRY_AVAILABLE || resSa == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE) {
                            ttsHasArabic = true
                        } else {
                            val resAr = tts?.setLanguage(arAny) ?: TextToSpeech.LANG_NOT_SUPPORTED
                            ttsHasArabic = (resAr == TextToSpeech.LANG_AVAILABLE || resAr == TextToSpeech.LANG_COUNTRY_AVAILABLE || resAr == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                            val attrs = AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                            tts?.setAudioAttributes(attrs)
                        }
                        tts?.setSpeechRate(1.0f)
                        ttsReady = true
                        ttsInitError = ""
                    } catch (e: Exception) {
                        ttsReady = false
                        ttsInitError = e.message ?: "tts_config_error"
                    }
                } else {
                    ttsReady = false
                    ttsInitError = "tts_init_failed_$status"
                }
            }
        } catch (e: Exception) {
            ttsReady = false
            ttsInitError = e.message ?: "tts_exception"
        }
    }

    private fun readAudioStatusJson(): JSONObject {
        val obj = JSONObject()
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val mediaVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val ringerMode = am.ringerMode
            val isStreamMuted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.isStreamMute(AudioManager.STREAM_MUSIC)
            } else {
                mediaVol <= 0
            }
            obj.put("supported", true)
            obj.put("ready", ttsReady)
            obj.put("hasArabic", ttsHasArabic)
            obj.put("mediaVolume", mediaVol)
            obj.put("maxVolume", maxVol)
            obj.put("ringerMode", ringerMode)
            obj.put("isMuted", isStreamMuted || mediaVol <= 0)
            obj.put("error", ttsInitError)
        } catch (e: Exception) {
            obj.put("supported", false)
            obj.put("ready", false)
            obj.put("error", e.message ?: "audio_status_error")
        }
        return obj
    }

    private fun requestVoiceAudioFocus(): Boolean {
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener { }
                    .build()
                voiceFocusRequest = req
                val res = am.requestAudioFocus(req)
                hasVoiceAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            } else {
                @Suppress("DEPRECATION")
                val res = am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                hasVoiceAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            }
            hasVoiceAudioFocus
        } catch (_: Exception) {
            false
        }
    }

    private fun abandonVoiceAudioFocus() {
        if (!hasVoiceAudioFocus) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                voiceFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        } catch (_: Exception) {}
        hasVoiceAudioFocus = false
    }

    private fun cancelVoiceWatchdog() {
        voiceWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        voiceWatchdogRunnable = null
    }

    private fun stopNativeVoiceInternal() {
        voiceQueueGen++
        voiceQueueNames.clear()
        cancelVoiceWatchdog()
        try {
            voicePlayer?.let { mp ->
                mp.setOnCompletionListener(null)
                mp.setOnErrorListener(null)
                try { if (mp.isPlaying) mp.stop() } catch (_: Exception) {}
                try { mp.reset() } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        abandonVoiceAudioFocus()
    }

    private fun releaseNativeVoicePlayer() {
        stopNativeVoiceInternal()
        try { voicePlayer?.release() } catch (_: Exception) {}
        voicePlayer = null
    }

    // v8.6.22 official: clips travel base64-embedded in assets/index.html
    // (flat text-only repo); materialize to cache on first use for MediaPlayer.
    private fun ensureVoiceClipFile(name: String): java.io.File? {
        return try {
            val dir = java.io.File(cacheDir, "voice")
            if (!dir.exists()) dir.mkdirs()
            val out = java.io.File(dir, "$name.mp3")
            if (out.exists() && out.length() > 0) return out
            try {
                assets.open("voice/$name.mp3").use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
                if (out.length() > 0) return out
            } catch (_: Exception) {}
            val html = assets.open("index.html").bufferedReader().use { it.readText() }
            val m = Regex("'" + name + "':\\s*'([A-Za-z0-9+/=]+)'").find(html) ?: return null
            val bytes = android.util.Base64.decode(m.groupValues[1], android.util.Base64.DEFAULT)
            out.writeBytes(bytes)
            if (out.length() > 0) out else null
        } catch (_: Exception) {
            null
        }
    }

    private fun playNextNativeVoiceClip(gen: Long, fallbackText: String) {
        if (gen != voiceQueueGen) return
        cancelVoiceWatchdog()
        if (voiceQueueNames.isEmpty()) {
            abandonVoiceAudioFocus()
            return
        }
        val safeName = voiceQueueNames.removeAt(0).replace(Regex("[^a-zA-Z0-9_]"), "")
        if (safeName.isEmpty()) {
            playNextNativeVoiceClip(gen, fallbackText)
            return
        }
        try {
            val clipFile = ensureVoiceClipFile(safeName) ?: throw Exception("clip missing")
            val mp = voicePlayer ?: MediaPlayer().also { voicePlayer = it }
            mp.setOnCompletionListener(null)
            mp.setOnErrorListener(null)
            mp.reset()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
            } else {
                @Suppress("DEPRECATION")
                mp.setAudioStreamType(AudioManager.STREAM_MUSIC)
            }
            mp.setDataSource(clipFile.absolutePath)
            var advanced = false
            val advanceNext = {
                if (!advanced && gen == voiceQueueGen) {
                    advanced = true
                    cancelVoiceWatchdog()
                    mainHandler.post { playNextNativeVoiceClip(gen, fallbackText) }
                }
            }
            mp.setOnCompletionListener { advanceNext() }
            mp.setOnErrorListener { _, _, _ ->
                advanceNext()
                true
            }
            val wd = Runnable { advanceNext() }
            voiceWatchdogRunnable = wd
            mainHandler.postDelayed(wd, 7000L)
            mp.prepare()
            mp.start()
        } catch (_: Exception) {
            // If an individual clip asset is missing/unreadable, move to next clip (or fallback TTS on last failure)
            if (voiceQueueNames.isNotEmpty()) {
                mainHandler.post { playNextNativeVoiceClip(gen, fallbackText) }
            } else {
                abandonVoiceAudioFocus()
                if (fallbackText.isNotEmpty() && ttsReady && nativeTts != null) {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                            nativeTts?.speak(fallbackText, TextToSpeech.QUEUE_FLUSH, null, "madar_fb_" + System.currentTimeMillis())
                        } else {
                            @Suppress("DEPRECATION")
                            nativeTts?.speak(fallbackText, TextToSpeech.QUEUE_FLUSH, null)
                        }
                    } catch (_: Exception) {}
                }
            }
        }
    }

    inner class AndroidBleBridge {
        @JavascriptInterface
        fun playVoiceClipQueue(namesJson: String, fallbackText: String): Boolean {
            return try {
                val arr = JSONArray(namesJson)
                if (arr.length() == 0) return false
                val list = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val n = arr.optString(i, "").replace(Regex("[^a-zA-Z0-9_]"), "")
                    if (n.isNotEmpty()) list.add(n)
                }
                if (list.isEmpty()) return false
                val status = readAudioStatusJson()
                if (status.optBoolean("isMuted", false)) return false
                // Confirm first clip can be materialized before claiming playback
                if (ensureVoiceClipFile(list[0]) == null) return false
                mainHandler.post {
                    stopNativeVoiceInternal()
                    val gen = voiceQueueGen
                    voiceQueueNames = list
                    requestVoiceAudioFocus()
                    playNextNativeVoiceClip(gen, fallbackText.trim())
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun stopVoice() {
            mainHandler.post { stopNativeVoiceInternal() }
        }
        @JavascriptInterface
        fun speakText(textRaw: String): Boolean {
            val text = textRaw.trim()
            if (text.isEmpty() || !ttsReady || nativeTts == null) return false
            return try {
                val status = readAudioStatusJson()
                if (status.optBoolean("isMuted", false)) return false
                val tts = nativeTts ?: return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "madar_" + System.currentTimeMillis()) == TextToSpeech.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    tts.speak(text, TextToSpeech.QUEUE_FLUSH, null) == TextToSpeech.SUCCESS
                }
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun speakTextLang(textRaw: String, langRaw: String): Boolean {
            val text = textRaw.trim()
            if (text.isEmpty() || !ttsReady || nativeTts == null) return false
            return try {
                val status = readAudioStatusJson()
                if (status.optBoolean("isMuted", false)) return false
                val tts = nativeTts ?: return false
                // v8.6.23: English guidance uses device TTS in English; Arabic keeps ar-SA.
                if (langRaw.trim().lowercase().startsWith("en")) {
                    tts.language = Locale.US
                } else {
                    tts.language = Locale("ar", "SA")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "madar_" + System.currentTimeMillis()) == TextToSpeech.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    tts.speak(text, TextToSpeech.QUEUE_FLUSH, null) == TextToSpeech.SUCCESS
                }
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun getAudioStatus(): String {
            return readAudioStatusJson().toString()
        }

        @JavascriptInterface
        fun testVoice(sampleText: String): String {
            val res = readAudioStatusJson()
            val text = sampleText.trim().ifEmpty { "تجربة صوت مدار، الإرشاد الصوتي يعمل بنجاح" }
            if (!ttsReady || nativeTts == null) {
                res.put("ok", false)
                res.put("reason", if (ttsInitError.isNotEmpty()) ttsInitError else "tts_not_ready")
                return res.toString()
            }
            if (res.optBoolean("isMuted", false)) {
                res.put("ok", false)
                res.put("reason", "media_muted")
                return res.toString()
            }
            val spoken = speakText(text)
            res.put("ok", spoken)
            res.put("reason", if (spoken) (if (ttsHasArabic) "ok" else "ok_no_arabic_pack") else "speak_failed")
            return res.toString()
        }

        // v8.6.24-beta: Smart assistant via Firebase AI Logic (Gemini Developer
        // API, free Spark tier). No Gemini API key in the app; Firebase
        // authorizes server-side and App Check attests the request.
        @JavascriptInterface
        fun askSmartAssistant(promptRaw: String, requestIdRaw: String) {
            val requestId = requestIdRaw.replace(Regex("[^a-zA-Z0-9_-]"), "").take(64)
            val prompt = promptRaw.trim().take(4000)
            fun reply(ok: Boolean, payload: String) {
                runOnUiThread {
                    try {
                        webView.evaluateJavascript(
                            "window.onSmartAssistantResult && window.onSmartAssistantResult(" +
                                JSONObject.quote(requestId) + "," + ok + "," + JSONObject.quote(payload) + ");",
                            null
                        )
                    } catch (_: Exception) {}
                }
            }
            if (requestId.isEmpty() || prompt.isEmpty()) { reply(false, "UNAVAILABLE|empty request"); return }
            CoroutineScope(Dispatchers.IO).launch {
                // v8.6.27-beta: surface the real error (class + message, no
                // secrets) so a screenshot identifies the failure; fall back
                // once to the older Flash-Lite if the model id is rejected.
                fun detail(e: Exception): String =
                    (e.javaClass.simpleName + ": " + (e.message ?: ""))
                        .replace(Regex("[\\r\\n|]+"), " ").trim().take(220)
                suspend fun callModel(modelName: String): String {
                    val model = Firebase.ai(backend = GenerativeBackend.googleAI())
                        .generativeModel(
                            modelName = modelName,
                            generationConfig = generationConfig {
                                temperature = 0.2f
                                maxOutputTokens = 512
                                responseMimeType = "application/json"
                            }
                        )
                    return model.generateContent(prompt).text?.trim().orEmpty()
                }
                try {
                    var text = callModel("gemini-3.5-flash-lite")
                    if (text.isEmpty()) reply(false, "UNAVAILABLE|empty model response")
                    else reply(true, text)
                } catch (e: Exception) {
                    val msg = (e.message ?: "") + " " + e.javaClass.simpleName
                    val modelGone = msg.contains("NOT_FOUND", true) ||
                        msg.contains("not found", true) || msg.contains("404")
                    if (modelGone) {
                        try {
                            val text = callModel("gemini-3.1-flash-lite")
                            if (text.isNotEmpty()) { reply(true, text); return@launch }
                        } catch (e2: Exception) {
                            reply(false, "UNAVAILABLE|fallback " + detail(e2)); return@launch
                        }
                    }
                    val code = when {
                        msg.contains("429") || msg.contains("quota", true) ||
                            msg.contains("RESOURCE_EXHAUSTED", true) -> "QUOTA"
                        else -> "UNAVAILABLE"
                    }
                    reply(false, code + "|" + detail(e))
                }
            }
        }

        // v8.6.27-beta: App Check probe so the status line reflects a real
        // attestation result on open, with the error detail for diagnosis.
        @JavascriptInterface
        fun probeSmartAssistant(requestIdRaw: String) {
            val requestId = requestIdRaw.replace(Regex("[^a-zA-Z0-9_-]"), "").take(64)
            fun reply(ok: Boolean, payload: String) {
                runOnUiThread {
                    try {
                        webView.evaluateJavascript(
                            "window.onSmartAssistantProbe && window.onSmartAssistantProbe(" +
                                JSONObject.quote(requestId) + "," + ok + "," + JSONObject.quote(payload) + ");",
                            null
                        )
                    } catch (_: Exception) {}
                }
            }
            try {
                FirebaseAppCheck.getInstance().getAppCheckToken(false)
                    .addOnSuccessListener { reply(true, "appcheck token ok") }
                    .addOnFailureListener { e ->
                        val d = (e.javaClass.simpleName + ": " + (e.message ?: ""))
                            .replace(Regex("[\\r\\n|]+"), " ").trim().take(220)
                        reply(false, d)
                    }
            } catch (e: Exception) {
                reply(false, e.javaClass.simpleName + ": " + (e.message ?: ""))
            }
        }

        @JavascriptInterface
        fun getFirebaseIdToken(): String {
            val user = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser ?: return ""
            user.getIdToken(false).addOnCompleteListener { task ->
                val token = if (task.isSuccessful) task.result?.token.orEmpty() else ""
                runOnUiThread {
                    webView.evaluateJavascript("window.onFirebaseIdTokenReady && window.onFirebaseIdTokenReady(" + org.json.JSONObject.quote(token) + ");", null)
                }
            }
            return ""
        }
        @JavascriptInterface
        fun connectHeartRate() {
            mainHandler.post { checkBlePermissionsAndScan() }
        }

        @JavascriptInterface
        fun checkAppUpdate() {
            checkForGitHubUpdate(manual = true)
        }

        @JavascriptInterface
        fun checkAppUpdateSilent() {
            checkForGitHubUpdate(manual = false)
        }

        @JavascriptInterface
        fun downloadAndInstallUpdate(apkUrl: String) {
            downloadApkAndInstall(apkUrl)
        }



        @JavascriptInterface
        fun loginExistingUser(usernameRaw: String, pin: String, emailRaw: String) {
            val uname = usernameRaw.trim().lowercase().replace("@", "")
            val email = emailRaw.trim().lowercase()
            if (uname.length < 3) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("اسم المستخدم يجب أن يكون 3 أحرف على الأقل") + ", '', 'login', 'INVALID_USERNAME');", null)
                }
                return
            }
            if (pin.length < 6) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("كلمة المرور يجب أن تكون 6 أحرف أو أرقام على الأقل") + ", '', 'login', 'INVALID_PIN');", null)
                }
                return
            }
            ensureAuthSession { sessionUid ->
                val userRef = firestore.collection("users").document(uname)
                userRef.get()
                    .addOnSuccessListener { doc ->
                        if (doc == null || !doc.exists()) {
                            mainHandler.post {
                                webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("الحساب غير موجود. تأكد من اسم المستخدم أو انتقل إلى تبويب «إنشاء حساب».") + ", '', 'login', 'USER_NOT_FOUND');", null)
                            }
                            return@addOnSuccessListener
                        }
                        if (doc.getBoolean("banned") == true) {
                            mainHandler.post {
                                webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("تم حظر هذا الحساب من قِبل الإدارة") + ", '', 'login', 'BANNED');", null)
                            }
                            return@addOnSuccessListener
                        }
                        val legacyEmail = (doc.getString("recoveryContact")
                            ?: doc.getString("loginEmail")
                            ?: doc.getString("email")
                            ?: "").trim().lowercase()
                        val dName = doc.getString("displayName") ?: uname
                        val tKm = doc.getDouble("totalKm") ?: 0.0
                        val tRides = doc.getLong("totalRides") ?: 0L
                        val docRole = doc.getString("role") ?: "user"
                        val finishLogin = { uid: String, finalEmail: String ->
                            val profile = JSONObject().apply {
                                put("username", uname)
                                put("displayName", dName)
                                put("totalKm", tKm)
                                put("totalRides", tRides)
                                put("recoveryContact", finalEmail)
                                put("role", docRole)
                                put("authUid", uid)
                                put("longestKm", doc.getDouble("longestKm") ?: 0.0)
                                put("weekKm", doc.getDouble("weekKm") ?: 0.0)
                                put("monthKm", doc.getDouble("monthKm") ?: 0.0)
                                put("weekKey", doc.getString("weekKey") ?: "")
                                put("monthKey", doc.getString("monthKey") ?: "")
                                put("showInLeaderboard", doc.getBoolean("showInLeaderboard") ?: true)
                            }
                            mainHandler.post {
                                webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(true, " + JSONObject.quote("تم تسجيل الدخول بنجاح") + ", " + JSONObject.quote(profile.toString()) + ", 'login', '');", null)
                            }
                        }
                        val aliasPrimary = "${uname.replace(Regex("[^a-z0-9_.-]"), "").take(30)}@users.madar.app"
                        // v8.6.63: one-time legacy migration that PERSISTS: create the
                        // <uname>@users.madar.app alias account with the same password,
                        // rebind private/info + transfer users doc authUid/authMode to it,
                        // delete the legacy Auth account, then sign in by alias.
                        // After this, username+password only works on any device.
                        val migrateThenFinish = { legacyUid: String, legacyEmailUsed: String ->
                            try {
                                val opts = FirebaseApp.getInstance().options
                                val migApp = try { FirebaseApp.getInstance("madarMig") } catch (_: Exception) { FirebaseApp.initializeApp(this@MainActivity, opts, "madarMig") }
                                val migAuth = FirebaseAuth.getInstance(migApp)
                                val afterAlias = { uid2: String ->
                                    userRef.collection("private").document("info")
                                        .set(hashMapOf("authUid" to uid2, "recoveryContact" to legacyEmailUsed, "recoveryEmailConfirmed" to false, "updatedAtMs" to System.currentTimeMillis()), SetOptions.merge())
                                        .addOnCompleteListener {
                                            userRef.update(hashMapOf<String, Any>("authUid" to uid2, "authMode" to "username_v1", "hasRecoveryEmail" to true))
                                                .addOnSuccessListener {
                                                    val signInAlias = {
                                                        firebaseAuth.signInWithEmailAndPassword(aliasPrimary, pin)
                                                            .addOnSuccessListener { r -> finishLogin(r.user?.uid ?: uid2, aliasPrimary) }
                                                            .addOnFailureListener { finishLogin(uid2, aliasPrimary) }
                                                    }
                                                    val legacyUser = firebaseAuth.currentUser
                                                    if (legacyUser != null && legacyUser.uid == legacyUid) {
                                                        legacyUser.delete().addOnCompleteListener { signInAlias() }
                                                    } else signInAlias()
                                                }
                                                .addOnFailureListener { finishLogin(legacyUid, legacyEmailUsed) }
                                        }
                                }
                                migAuth.createUserWithEmailAndPassword(aliasPrimary, pin)
                                    .addOnSuccessListener { r ->
                                        val uid2 = r.user?.uid ?: ""
                                        migAuth.signOut()
                                        if (uid2.isNotEmpty()) afterAlias(uid2) else finishLogin(legacyUid, legacyEmailUsed)
                                    }
                                    .addOnFailureListener {
                                        migAuth.signInWithEmailAndPassword(aliasPrimary, pin)
                                            .addOnSuccessListener { r ->
                                                val uid2 = r.user?.uid ?: ""
                                                migAuth.signOut()
                                                if (uid2.isNotEmpty()) afterAlias(uid2) else finishLogin(legacyUid, legacyEmailUsed)
                                            }
                                            .addOnFailureListener { finishLogin(legacyUid, legacyEmailUsed) }
                                    }
                            } catch (_: Exception) {
                                finishLogin(legacyUid, legacyEmailUsed)
                            }
                        }
                        // v8.6.64: alias (<uname>@users.madar.app) FIRST always.
                        // After migration the legacy Auth account is deleted, but the
                        // users doc may still carry loginEmail/email/recoveryContact;
                        // trying that stale legacy email first (8.6.63) failed with
                        // WRONG_CREDENTIALS and never reached the alias. Legacy email
                        // is now only a fallback for not-yet-migrated accounts.
                        val docAuthMode = (doc.getString("authMode") ?: "").trim()
                        val wrongCreds = {
                            mainHandler.post {
                                webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("كلمة المرور أو البريد الإلكتروني غير صحيح لهذا الحساب") + ", '', 'login', 'WRONG_CREDENTIALS');", null)
                            }
                        }
                        val attemptSignIn = { targetEmail: String, isMigration: Boolean ->
                            firebaseAuth.signInWithEmailAndPassword(targetEmail, pin)
                                .addOnSuccessListener { authRes ->
                                    val uidNow = authRes.user?.uid ?: sessionUid
                                    if (isMigration && targetEmail != aliasPrimary) migrateThenFinish(uidNow, targetEmail)
                                    else finishLogin(uidNow, targetEmail)
                                }
                                .addOnFailureListener {
                                    if (targetEmail != aliasPrimary) {
                                        // Already migrated? The alias may be the live account.
                                        firebaseAuth.signInWithEmailAndPassword(aliasPrimary, pin)
                                            .addOnSuccessListener { r -> finishLogin(r.user?.uid ?: sessionUid, aliasPrimary) }
                                            .addOnFailureListener { wrongCreds() }
                                    } else wrongCreds()
                                }
                        }
                        if (email.contains("@")) {
                            attemptSignIn(email, true)
                        } else {
                            firebaseAuth.signInWithEmailAndPassword(aliasPrimary, pin)
                                .addOnSuccessListener { authRes -> finishLogin(authRes.user?.uid ?: sessionUid, aliasPrimary) }
                                .addOnFailureListener {
                                    if (docAuthMode != "username_v1" && legacyEmail.contains("@")) {
                                        attemptSignIn(legacyEmail, true)
                                    } else if (docAuthMode == "username_v1") {
                                        wrongCreds()
                                    } else {
                                        mainHandler.post {
                                            webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("حسابك من النظام القديم — أثبت هويتك ببريدك المسجّل مرة واحدة فقط لترحيله.") + ", '', 'login', 'MIGRATION_EMAIL_REQUIRED');", null)
                                        }
                                    }
                                }
                        }
                        if (false) {
                            userRef.collection("private").document("info").get()
                                .addOnSuccessListener { privDoc ->
                                    val privEmail = (privDoc.getString("recoveryContact") ?: "").trim().lowercase()
                                    if (privEmail.contains("@")) {
                                        attemptSignIn(privEmail, true)
                                    } else {
                                        val aliasEmail = "${uname.replace(Regex("[^a-z0-9_.-]"), "")}@users.madar.app"
                                        firebaseAuth.signInWithEmailAndPassword(aliasEmail, pin)
                                            .addOnSuccessListener { authRes -> finishLogin(authRes.user?.uid ?: sessionUid, aliasEmail) }
                                            .addOnFailureListener {
                                                mainHandler.post {
                                                    webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("هذا الحساب مسجّل ببريد إلكتروني مخفي لحماية الخصوصية. أدخل بريدك المسجّل مرة واحدة لإتمام الدخول وحفظه على هذا الجهاز.") + ", '', 'login', 'EMAIL_REQUIRED');", null)
                                                }
                                            }
                                    }
                                }
                                .addOnFailureListener {
                                    val aliasEmail = "${uname.replace(Regex("[^a-z0-9_.-]"), "")}@users.madar.app"
                                    firebaseAuth.signInWithEmailAndPassword(aliasEmail, pin)
                                        .addOnSuccessListener { authRes -> finishLogin(authRes.user?.uid ?: sessionUid, aliasEmail) }
                                        .addOnFailureListener {
                                            mainHandler.post {
                                                webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("هذا الحساب مسجّل ببريد إلكتروني مخفي لحماية الخصوصية. أدخل بريدك المسجّل مرة واحدة لإتمام الدخول وحفظه على هذا الجهاز.") + ", '', 'login', 'EMAIL_REQUIRED');", null)
                                            }
                                        }
                                }
                        }
                    }
                    .addOnFailureListener {
                        mainHandler.post {
                            webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("تعذر التحقق من الحساب حالياً، حاول مرة أخرى") + ", '', 'login', 'NETWORK_ERROR');", null)
                        }
                    }
            }
        }

        @JavascriptInterface
        fun sendLegacyPasswordReset(emailRaw: String) {
            val email = emailRaw.trim().lowercase()
            if (!email.contains("@") || !email.contains(".")) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onLegacyResetResult && window.onLegacyResetResult(false, " + JSONObject.quote("أدخل بريدك المسجّل أولاً") + ");", null)
                }
                return
            }
            firebaseAuth.sendPasswordResetEmail(email)
                .addOnSuccessListener {
                    mainHandler.post {
                        webView.evaluateJavascript("window.onLegacyResetResult && window.onLegacyResetResult(true, " + JSONObject.quote("إن كان البريد مسجلاً في حساب مدار، سيصلك رابط إعادة تعيين كلمة المرور خلال دقائق. افتحه وعيّن كلمة مرور جديدة ثم ارجع هنا.") + ");", null)
                    }
                }
                .addOnFailureListener {
                    mainHandler.post {
                        webView.evaluateJavascript("window.onLegacyResetResult && window.onLegacyResetResult(false, " + JSONObject.quote("تعذر إرسال رابط إعادة التعيين الآن.") + ");", null)
                    }
                }
        }

        @JavascriptInterface
        fun getRecoveryApiBase(): String {
            return try {
                val ai = packageManager.getApplicationInfo(packageName, android.content.pm.PackageManager.GET_META_DATA)
                ai.metaData?.getString("madar.recovery.api.base") ?: ""
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun saveRecoveryEmailPrivate(usernameRaw: String, emailRaw: String) {
            val uname = usernameRaw.trim().lowercase().replace("@", "")
            val email = emailRaw.trim().lowercase()
            val uid = firebaseAuth.currentUser?.uid ?: return
            if (uname.length < 3 || !email.contains("@") || !email.contains(".")) return
            firestore.collection("users").document(uname)
                .collection("private").document("info")
                .set(hashMapOf(
                    "authUid" to uid,
                    "recoveryContact" to email,
                    "recoveryEmailConfirmed" to false,
                    "updatedAtMs" to System.currentTimeMillis()
                ), SetOptions.merge())
        }

        @JavascriptInterface
        fun registerNewUser(usernameRaw: String, displayName: String, pin: String, emailRaw: String) {
            val uname = usernameRaw.trim().lowercase().replace("@", "")
            val email = emailRaw.trim().lowercase()
            if (uname.length < 3) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("اسم المستخدم يجب أن يكون 3 أحرف على الأقل") + ", '', 'signup', 'INVALID_USERNAME');", null)
                }
                return
            }
            if (pin.length < 6) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("كلمة المرور يجب أن تكون 6 أحرف أو أرقام على الأقل") + ", '', 'signup', 'INVALID_PIN');", null)
                }
                return
            }
            if (!email.contains("@") || !email.contains(".")) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("أدخل بريداً إلكترونياً صحيحاً لإنشاء الحساب واسترجاعه مجاناً") + ", '', 'signup', 'INVALID_EMAIL');", null)
                }
                return
            }
            ensureAuthSession { sessionUid ->
                val userRef = firestore.collection("users").document(uname)
                userRef.get()
                    .addOnSuccessListener { doc ->
                        if (doc != null && doc.exists()) {
                            mainHandler.post {
                                webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("اسم المستخدم مسجّل مسبقاً. انتقل إلى تبويب «تسجيل الدخول» للدخول إلى حسابك.") + ", '', 'signup', 'USERNAME_EXISTS');", null)
                            }
                            return@addOnSuccessListener
                        }
                        val cleanAlias = "${uname.replace(Regex("[^a-z0-9_.-]"), "").take(30)}@users.madar.app"
                        firebaseAuth.createUserWithEmailAndPassword(cleanAlias, pin)
                            .addOnSuccessListener { authRes ->
                                val uid = authRes.user?.uid ?: sessionUid
                                val newUser = hashMapOf(
                                    "username" to uname,
                                    "displayName" to displayName.ifBlank { uname },
                                    "authUid" to uid,
                                    "role" to "user",
                                    "authMode" to "username_v1",
                                    "hasRecoveryEmail" to false,
                                    "totalKm" to 0.0,
                                    "totalRides" to 0L,
                                    "createdAt" to System.currentTimeMillis(),
                                    "signupPlatform" to "android",
                                    "signupNotifyPending" to true
                                )
                                userRef.set(newUser)
                                    .addOnSuccessListener {
                                        userRef.collection("private").document("info")
                                            .set(hashMapOf("recoveryContact" to email, "recoveryEmailConfirmed" to false, "authUid" to uid, "updatedAtMs" to System.currentTimeMillis()), SetOptions.merge())
                                        val profile = JSONObject().apply {
                                            put("username", uname)
                                            put("displayName", displayName.ifBlank { uname })
                                            put("totalKm", 0.0)
                                            put("totalRides", 0L)
                                            put("recoveryContact", email)
                                            put("authUid", uid)
                                        }
                                        mainHandler.post {
                                            webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(true, " + JSONObject.quote("تم إنشاء حسابك بنجاح!") + ", " + JSONObject.quote(profile.toString()) + ", 'signup', '');", null)
                                        }
                                    }
                                    .addOnFailureListener {
                                        mainHandler.post {
                                            webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("تعذر حفظ بيانات الحساب الجديد") + ", '', 'signup', 'SAVE_ERROR');", null)
                                        }
                                    }
                            }
                            .addOnFailureListener { e ->
                                val msgRaw = (e.localizedMessage ?: "").lowercase()
                                val isCollision = e is com.google.firebase.auth.FirebaseAuthUserCollisionException || msgRaw.contains("already in use")
                                val msgAr = if (isCollision) "البريد الإلكتروني مسجّل مسبقاً. انتقل إلى تبويب «تسجيل الدخول» أو استخدم بريداً آخر." else "تعذر إنشاء الحساب، تأكد من البريد وكلمة المرور"
                                val code = if (isCollision) "EMAIL_EXISTS" else "SIGNUP_ERROR"
                                mainHandler.post {
                                    webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote(msgAr) + ", '', 'signup', '" + code + "');", null)
                                }
                            }
                    }
                    .addOnFailureListener {
                        mainHandler.post {
                            webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("تعذر التحقق من توفر اسم المستخدم") + ", '', 'signup', 'NETWORK_ERROR');", null)
                        }
                    }
            }
        }

        @JavascriptInterface
        fun registerOrLoginUser(usernameRaw: String, displayName: String, pin: String, recoveryContact: String) {
            val uname = usernameRaw.trim().lowercase().replace("@", "")
            val email = recoveryContact.trim().lowercase()
            if (uname.length < 3) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("اسم المستخدم يجب أن يكون 3 أحرف على الأقل") + ", '');", null)
                }
                return
            }
            if (pin.length < 6) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("كلمة المرور يجب أن تكون 6 أحرف أو أرقام على الأقل") + ", '');", null)
                }
                return
            }
            ensureAuthSession { sessionUid ->
                val userRef = firestore.collection("users").document(uname)
                userRef.get()
                    .addOnSuccessListener { doc ->
                        if (doc != null && doc.exists()) {
                            val legacyEmail = (doc.getString("recoveryContact") ?: "").trim().lowercase()
                            val dName = doc.getString("displayName") ?: displayName
                            val tKm = doc.getDouble("totalKm") ?: 0.0
                            val tRides = doc.getLong("totalRides") ?: 0L
                            val savedPin = doc.getString("pin") ?: ""

                            val isBanned = doc.getBoolean("banned") ?: false
                            if (isBanned) {
                                mainHandler.post {
                                    webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("تم حظر هذا الحساب من قِبل الإدارة") + ", '');", null)
                                }
                                return@addOnSuccessListener
                            }
                            val docRole = doc.getString("role") ?: "user"
                            val finishLogin = { uid: String, finalEmail: String ->
                                val pubUpdates = hashMapOf<String, Any>(
                                    "authUid" to uid,
                                    "pin" to FieldValue.delete(),
                                    "recoveryContact" to FieldValue.delete()
                                )
                                userRef.update(pubUpdates)
                                if (finalEmail.contains("@")) {
                                    userRef.collection("private").document("info")
                                        .set(hashMapOf("recoveryContact" to finalEmail, "authUid" to uid), SetOptions.merge())
                                }
                                val profile = JSONObject().apply {
                                    put("username", uname)
                                    put("displayName", dName)
                                    put("totalKm", tKm)
                                    put("totalRides", tRides)
                                    put("recoveryContact", finalEmail)
                                    put("role", docRole)
                                    put("authUid", uid)
                                    put("longestKm", doc.getDouble("longestKm") ?: 0.0)
                                    put("weekKm", doc.getDouble("weekKm") ?: 0.0)
                                    put("monthKm", doc.getDouble("monthKm") ?: 0.0)
                                    put("weekKey", doc.getString("weekKey") ?: "")
                                    put("monthKey", doc.getString("monthKey") ?: "")
                                    put("showInLeaderboard", doc.getBoolean("showInLeaderboard") ?: true)
                                }
                                mainHandler.post {
                                    webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(true, " + JSONObject.quote("تم تسجيل الدخول بنجاح") + ", " + JSONObject.quote(profile.toString()) + ");", null)
                                }
                            }

                            val attemptEmailLogin = { targetEmail: String ->
                                firebaseAuth.signInWithEmailAndPassword(targetEmail, pin)
                                    .addOnSuccessListener { authRes ->
                                        val uid = authRes.user?.uid ?: firebaseAuth.currentUser?.uid ?: sessionUid
                                        finishLogin(uid, targetEmail)
                                    }
                                    .addOnFailureListener {
                                        if (savedPin.isNotEmpty() && savedPin == pin) {
                                            // Legacy migration: create Firebase Auth user with existing pin, then delete pin from Firestore
                                            firebaseAuth.createUserWithEmailAndPassword(targetEmail, pin)
                                                .addOnSuccessListener { authRes ->
                                                    val uid = authRes.user?.uid ?: firebaseAuth.currentUser?.uid ?: sessionUid
                                                    finishLogin(uid, targetEmail)
                                                }
                                                .addOnFailureListener {
                                                    finishLogin(sessionUid, targetEmail)
                                                }
                                        } else {
                                            mainHandler.post {
                                                webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("كلمة المرور أو البريد الإلكتروني غير صحيح لهذا الحساب") + ", '');", null)
                                            }
                                        }
                                    }
                            }

                            val loginEmail = legacyEmail.ifBlank { email }
                            if (loginEmail.contains("@")) {
                                attemptEmailLogin(loginEmail)
                            } else {
                                // Check private/info if already owner, otherwise check legacy pin
                                userRef.collection("private").document("info").get()
                                    .addOnSuccessListener { privDoc ->
                                        val privEmail = (privDoc.getString("recoveryContact") ?: "").trim().lowercase()
                                        if (privEmail.contains("@")) {
                                            attemptEmailLogin(privEmail)
                                        } else if (savedPin.isNotEmpty() && savedPin == pin) {
                                            userRef.update("authUid", sessionUid)
                                            val profile = JSONObject().apply {
                                                put("username", uname)
                                                put("displayName", dName)
                                                put("totalKm", tKm)
                                                put("totalRides", tRides)
                                                put("recoveryContact", "")
                                            }
                                            mainHandler.post {
                                                webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(true, " + JSONObject.quote("تم تسجيل الدخول بنجاح") + ", " + JSONObject.quote(profile.toString()) + ");", null)
                                            }
                                        } else {
                                            mainHandler.post {
                                                webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("أدخل بريدك الإلكتروني المسجل في خانة الإيميل لإتمام الدخول") + ", '');", null)
                                            }
                                        }
                                    }
                                    .addOnFailureListener {
                                        if (savedPin.isNotEmpty() && savedPin == pin) {
                                            userRef.update("authUid", sessionUid)
                                            val profile = JSONObject().apply {
                                                put("username", uname)
                                                put("displayName", dName)
                                                put("totalKm", tKm)
                                                put("totalRides", tRides)
                                                put("recoveryContact", "")
                                            }
                                            mainHandler.post {
                                                webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(true, " + JSONObject.quote("تم تسجيل الدخول بنجاح") + ", " + JSONObject.quote(profile.toString()) + ");", null)
                                            }
                                        } else {
                                            mainHandler.post {
                                                webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("أدخل بريدك الإلكتروني المسجل في خانة الإيميل لإتمام الدخول") + ", '');", null)
                                            }
                                        }
                                    }
                            }
                        } else {
                            if (!email.contains("@") || !email.contains(".")) {
                                mainHandler.post {
                                    webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote("أدخل بريداً إلكترونياً صحيحاً لإنشاء الحساب واسترجاعه مجاناً") + ", '');", null)
                                }
                                return@addOnSuccessListener
                            }
                            firebaseAuth.createUserWithEmailAndPassword(email, pin)
                                .addOnSuccessListener { authRes ->
                                    val uid = authRes.user?.uid ?: firebaseAuth.currentUser?.uid ?: sessionUid
                                    val newUser = hashMapOf(
                                        "username" to uname,
                                        "displayName" to displayName.ifBlank { uname },
                                        "authUid" to uid,
                                        "role" to "user",
                                        "totalKm" to 0.0,
                                        "totalRides" to 0L,
                                        "createdAt" to System.currentTimeMillis(),
                                        "signupPlatform" to "android",
                                        "signupNotifyPending" to true
                                    )
                                    userRef.set(newUser)
                                        .addOnSuccessListener {
                                            userRef.collection("private").document("info")
                                                .set(hashMapOf("recoveryContact" to email, "authUid" to uid), SetOptions.merge())
                                            val profile = JSONObject().apply {
                                                put("username", uname)
                                                put("displayName", displayName.ifBlank { uname })
                                                put("totalKm", 0.0)
                                                put("totalRides", 0L)
                                                put("recoveryContact", email)
                                            }
                                            mainHandler.post {
                                                webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(true, " + JSONObject.quote("تم إنشاء حسابك بنجاح!") + ", " + JSONObject.quote(profile.toString()) + ");", null)
                                            }
                                        }
                                        .addOnFailureListener { e ->
                                            val msg = e.localizedMessage ?: "تعذر حفظ بيانات الحساب"
                                            mainHandler.post {
                                                webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote(msg) + ", '');", null)
                                            }
                                        }
                                }
                                .addOnFailureListener { e ->
                                    val raw = e.message ?: ""
                                    val msg = if (raw.contains("CONFIGURATION_NOT_FOUND", true) || raw.contains("OPERATION_NOT_ALLOWED", true) || raw.contains("not allowed", true)) {
                                        "خيار Email/Password غير مفعّل في Firebase Authentication! فعّله من Firebase Console ثم أعد المحاولة"
                                    } else {
                                        e.localizedMessage ?: "تعذر إنشاء الحساب، تأكد من تفعيل Email/Password في Firebase"
                                    }
                                    mainHandler.post {
                                        webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote(msg) + ", '');", null)
                                    }
                                }
                        }
                    }
                    .addOnFailureListener { e ->
                        val msg = e.localizedMessage ?: "تعذر الاتصال بقاعدة البيانات"
                        mainHandler.post {
                            webView.evaluateJavascript("window.onAuthResult && window.onAuthResult(false, " + JSONObject.quote(msg) + ", '');", null)
                        }
                    }
            }
        }

        @JavascriptInterface
        fun sendFreeEmailRecovery(emailRaw: String) {
            val email = emailRaw.trim().lowercase()
            if (!email.contains("@") || !email.contains(".")) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onEmailRecoveryResult && window.onEmailRecoveryResult(false, " + JSONObject.quote("أدخل بريداً إلكترونياً صحيحاً") + ", '');", null)
                }
                return
            }
            firebaseAuth.sendPasswordResetEmail(email)
                .addOnSuccessListener {
                    mainHandler.post {
                        webView.evaluateJavascript("window.onEmailRecoveryResult && window.onEmailRecoveryResult(true, " + JSONObject.quote("تم إرسال رابط استعادة كلمة المرور إلى بريدك الإلكتروني (تأكد من البريد الوارد أو Spam)") + ", '');", null)
                    }
                }
                .addOnFailureListener { e ->
                    val raw = e.message ?: ""
                    val msg = if (raw.contains("CONFIGURATION_NOT_FOUND", true) || raw.contains("OPERATION_NOT_ALLOWED", true) || raw.contains("not allowed", true)) {
                        "خيار Email/Password غير مفعّل في Firebase Console! افتح Authentication -> Sign-in method وفعّل Email/Password"
                    } else {
                        e.localizedMessage ?: "تعذر إرسال الإيميل، تأكد من صحة البريد وتفعيل Email/Password"
                    }
                    mainHandler.post {
                        webView.evaluateJavascript("window.onEmailRecoveryResult && window.onEmailRecoveryResult(false, " + JSONObject.quote(msg) + ", '');", null)
                    }
                }
        }

        @JavascriptInterface
        fun updateRecoveryAndPin(usernameRaw: String, recoveryRaw: String, newPinRaw: String) {
            val uname = usernameRaw.trim().lowercase().replace("@", "")
            val email = recoveryRaw.trim().lowercase()
            val newPin = newPinRaw.trim()
            if (uname.length < 3) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onSecurityUpdated && window.onSecurityUpdated(false, " + JSONObject.quote("اسم المستخدم غير صالح") + ", '');", null)
                }
                return
            }
            if (!email.contains("@") || !email.contains(".")) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onSecurityUpdated && window.onSecurityUpdated(false, " + JSONObject.quote("أدخل بريداً إلكترونياً صحيحاً") + ", '');", null)
                }
                return
            }
            if (newPin.isNotEmpty() && newPin.length < 6) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onSecurityUpdated && window.onSecurityUpdated(false, " + JSONObject.quote("كلمة المرور يجب أن تكون 6 أحرف أو أرقام على الأقل") + ", '');", null)
                }
                return
            }
            ensureAuthSession { sessionUid ->
                val userRef = firestore.collection("users").document(uname)
                userRef.get()
                    .addOnSuccessListener { doc ->
                        if (newPin.length < 6) {
                            mainHandler.post {
                                webView.evaluateJavascript("window.onSecurityUpdated && window.onSecurityUpdated(false, " + JSONObject.quote("يجب إدخال كلمة مرور جديدة من 6 أحرف أو أرقام على الأقل") + ", '');", null)
                            }
                            return@addOnSuccessListener
                        }
                        val finalPass = newPin

                        val savePrivateAndCleanPublic = { uid: String, toastMsg: String ->
                            val pubUpdates = hashMapOf<String, Any>(
                                "authUid" to uid,
                                "pin" to FieldValue.delete(),
                                "recoveryContact" to FieldValue.delete()
                            )
                            userRef.update(pubUpdates)
                            userRef.collection("private").document("info")
                                .set(hashMapOf("recoveryContact" to email, "authUid" to uid), SetOptions.merge())
                                .addOnSuccessListener {
                                    mainHandler.post {
                                        webView.evaluateJavascript("window.onSecurityUpdated && window.onSecurityUpdated(true, " + JSONObject.quote(toastMsg) + ", " + JSONObject.quote(email) + ");", null)
                                    }
                                }
                                .addOnFailureListener { e ->
                                    val msg = e.localizedMessage ?: "تعذر حفظ البريد الإلكتروني في الملف الخاص"
                                    mainHandler.post {
                                        webView.evaluateJavascript("window.onSecurityUpdated && window.onSecurityUpdated(false, " + JSONObject.quote(msg) + ", '');", null)
                                    }
                                }
                        }

                        firebaseAuth.createUserWithEmailAndPassword(email, finalPass)
                            .addOnSuccessListener { authRes ->
                                val uid = authRes.user?.uid ?: firebaseAuth.currentUser?.uid ?: sessionUid
                                savePrivateAndCleanPublic(uid, "تم ربط البريد الإلكتروني بحسابك بنجاح")
                            }
                            .addOnFailureListener { e ->
                                val raw = e.message ?: ""
                                val isCollision = e.javaClass.simpleName == "FirebaseAuthUserCollisionException" || raw.contains("already in use", ignoreCase = true)
                                if (isCollision) {
                                    if (newPin.length >= 6 && firebaseAuth.currentUser?.email?.equals(email, ignoreCase = true) == true) {
                                        firebaseAuth.currentUser?.updatePassword(newPin)
                                    }
                                    val curUid = firebaseAuth.currentUser?.uid ?: sessionUid
                                    savePrivateAndCleanPublic(curUid, "تم حفظ وتحديث البريد الإلكتروني المرتبط بحسابك بنجاح")
                                } else {
                                    val curUid = firebaseAuth.currentUser?.uid ?: sessionUid
                                    savePrivateAndCleanPublic(curUid, "تم حفظ البريد الإلكتروني في حسابك")
                                }
                            }
                    }
                    .addOnFailureListener { e ->
                        val msg = e.localizedMessage ?: "تعذر الاتصال بقاعدة البيانات"
                        mainHandler.post {
                            webView.evaluateJavascript("window.onSecurityUpdated && window.onSecurityUpdated(false, " + JSONObject.quote(msg) + ", '');", null)
                        }
                    }
            }
        }

        @JavascriptInterface
        fun sendPhoneOtp(phoneRaw: String) {
            val phone = normalizePhone(phoneRaw)
            if (!phone.startsWith("+") || phone.length < 10) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onOtpSent && window.onOtpSent(false, " + JSONObject.quote("أدخل رقم جوال صحيح مثل 05xxxxxxxx أو +9665xxxxxxxx") + ");", null)
                }
                return
            }
            pendingOtpPhone = phone
            mainHandler.post {
                val callbacks = object : PhoneAuthProvider.OnVerificationStateChangedCallbacks() {
                    override fun onVerificationCompleted(credential: PhoneAuthCredential) {
                        firebaseAuth.signInWithCredential(credential)
                            .addOnSuccessListener {
                                webView.evaluateJavascript("window.onOtpAutoVerified && window.onOtpAutoVerified(" + JSONObject.quote(phone) + ");", null)
                            }
                    }

                    override fun onVerificationFailed(e: FirebaseException) {
                        val msg = e.localizedMessage ?: "تعذر إرسال كود التأكيد، تأكد من تفعيل Phone في Firebase Authentication"
                        webView.evaluateJavascript("window.onOtpSent && window.onOtpSent(false, " + JSONObject.quote(msg) + ");", null)
                    }

                    override fun onCodeSent(verificationId: String, token: PhoneAuthProvider.ForceResendingToken) {
                        storedVerificationId = verificationId
                        webView.evaluateJavascript("window.onOtpSent && window.onOtpSent(true, " + JSONObject.quote(phone) + ");", null)
                    }
                }
                val options = PhoneAuthOptions.newBuilder(firebaseAuth)
                    .setPhoneNumber(phone)
                    .setTimeout(60L, TimeUnit.SECONDS)
                    .setActivity(this@MainActivity)
                    .setCallbacks(callbacks)
                    .build()
                PhoneAuthProvider.verifyPhoneNumber(options)
            }
        }

        @JavascriptInterface
        fun verifyOtpAndRecover(codeRaw: String, newPinRaw: String) {
            val vid = storedVerificationId
            val code = codeRaw.trim()
            if (vid.isNullOrBlank() || code.length < 4) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onOtpRecoverResult && window.onOtpRecoverResult(false, " + JSONObject.quote("اطلب كود التأكيد أولاً ثم أدخل الرمز الصحيح") + ", '');", null)
                }
                return
            }
            val cred = PhoneAuthProvider.getCredential(vid, code)
            firebaseAuth.signInWithCredential(cred)
                .addOnSuccessListener {
                    completePhoneRecovery(pendingOtpPhone, newPinRaw.trim())
                }
                .addOnFailureListener { e ->
                    val msg = e.localizedMessage ?: "كود التأكيد غير صحيح أو منتهي الصلاحية"
                    mainHandler.post {
                        webView.evaluateJavascript("window.onOtpRecoverResult && window.onOtpRecoverResult(false, " + JSONObject.quote(msg) + ", '');", null)
                    }
                }
        }

        @JavascriptInterface
        fun completePhoneRecoveryDirect(phoneRaw: String, newPinRaw: String) {
            completePhoneRecovery(normalizePhone(phoneRaw), newPinRaw.trim())
        }

        private fun completePhoneRecovery(phone: String, newPin: String) {
            mainHandler.post {
                webView.evaluateJavascript("window.onOtpRecoverResult && window.onOtpRecoverResult(false, " + JSONObject.quote("تم إيقاف الاسترجاع القديم لأسباب أمنية — استخدم استعادة كلمة المرور عبر البريد الإلكتروني") + ", '');", null)
            }
        }

        @JavascriptInterface
        fun recoverAccountByContact(contactRaw: String) {
            mainHandler.post {
                webView.evaluateJavascript("window.onAccountRecovered && window.onAccountRecovered(false, " + JSONObject.quote("تم إيقاف البحث القديم ببيانات الاسترجاع لحماية الخصوصية — استخدم البريد الإلكتروني") + ");", null)
            }
        }

        @JavascriptInterface
        fun resetPinWithRecovery(usernameRaw: String, contactRaw: String, newPinRaw: String) {
            mainHandler.post {
                webView.evaluateJavascript("window.onPinResetResult && window.onPinResetResult(false, " + JSONObject.quote("تم إيقاف إعادة تعيين الرمز القديم لأسباب أمنية — استخدم استعادة كلمة المرور عبر البريد الإلكتروني") + ");", null)
            }
        }

        @JavascriptInterface
        fun searchUserByUsername(queryRaw: String) {
            val uname = queryRaw.trim().lowercase().replace("@", "")
            if (uname.isBlank()) return
            firestore.collection("users").document(uname).get()
                .addOnSuccessListener { doc ->
                    if (doc != null && doc.exists()) {
                        val res = JSONObject().apply {
                            put("found", true)
                            put("username", uname)
                            put("displayName", doc.getString("displayName") ?: uname)
                            put("totalKm", doc.getDouble("totalKm") ?: 0.0)
                            put("totalRides", doc.getLong("totalRides") ?: 0L)
                            put("role", doc.getString("role") ?: "user")
                        }
                        mainHandler.post {
                            webView.evaluateJavascript("window.onUserSearchResult && window.onUserSearchResult(" + JSONObject.quote(res.toString()) + ");", null)
                        }
                    } else {
                        val res = JSONObject().apply { put("found", false); put("username", uname) }
                        mainHandler.post {
                            webView.evaluateJavascript("window.onUserSearchResult && window.onUserSearchResult(" + JSONObject.quote(res.toString()) + ");", null)
                        }
                    }
                }
        }

        @JavascriptInterface
        fun sendFriendRequest(myUsernameRaw: String, myDisplayName: String, targetUsernameRaw: String) {
            val me = myUsernameRaw.trim().lowercase().replace("@", "")
            val target = targetUsernameRaw.trim().lowercase().replace("@", "")
            if (me.isBlank() || target.isBlank() || me == target) return
            firestore.collection("users").document(target).get()
                .addOnSuccessListener { doc ->
                    if (doc == null || !doc.exists()) {
                        mainHandler.post {
                            webView.evaluateJavascript("window.onRideRoomError && window.onRideRoomError(" + JSONObject.quote("المستخدم غير موجود") + ");", null)
                        }
                        return@addOnSuccessListener
                    }
                    val targetName = doc.getString("displayName") ?: target
                    val callerUser = isCurrentNonAnonymousUser()
                    val targetUid = doc.getString("authUid") ?: ""
                    val myUid = callerUser?.uid ?: ""
                    if (myUid.isBlank() || targetUid.isBlank()) {
                        mainHandler.post {
                            webView.evaluateJavascript("window.showToast && window.showToast(" + JSONObject.quote("سجّل دخولك أولاً لإضافة الأصدقاء") + ", 'info');", null)
                        }
                        return@addOnSuccessListener
                    }
                    val targetKm = doc.getDouble("totalKm") ?: 0.0
                    val now = System.currentTimeMillis()
                    val safeTargetName = cleanDisplayName(targetName, target)
                    val safeMyName = cleanDisplayName(myDisplayName, me)
                    val myEntry = hashMapOf(
                        "ownerUid" to myUid,
                        "friendUid" to targetUid,
                        "username" to target,
                        "displayName" to safeTargetName,
                        "totalKm" to targetKm,
                        "status" to "pending_sent",
                        "updatedAt" to now
                    )
                    val targetEntry = hashMapOf(
                        "ownerUid" to targetUid,
                        "friendUid" to myUid,
                        "username" to me,
                        "displayName" to safeMyName,
                        "totalKm" to 0.0,
                        "status" to "pending_received",
                        "updatedAt" to now
                    )
                    firestore.collection("users").document(me).collection("friends").document(target).set(myEntry)
                    firestore.collection("users").document(target).collection("friends").document(me).set(targetEntry)
                    mainHandler.post {
                        webView.evaluateJavascript("window.showToast && window.showToast(" + JSONObject.quote("تم إرسال طلب الصداقة إلى @" + target) + ", 'success');", null)
                    }
                }
        }

        @JavascriptInterface
        fun respondFriendRequest(myUsernameRaw: String, friendUsernameRaw: String, accept: Boolean) {
            val me = myUsernameRaw.trim().lowercase().replace("@", "")
            val friend = friendUsernameRaw.trim().lowercase().replace("@", "")
            if (me.isBlank() || friend.isBlank()) return
            val myDoc = firestore.collection("users").document(me).collection("friends").document(friend)
            val friendDoc = firestore.collection("users").document(friend).collection("friends").document(me)
            if (accept) {
                myDoc.update("status", "accepted", "updatedAt", System.currentTimeMillis())
                friendDoc.update("status", "accepted", "updatedAt", System.currentTimeMillis())
            } else {
                myDoc.delete()
                friendDoc.delete()
            }
        }

        @JavascriptInterface
        fun listenToMySocial(myUsernameRaw: String) {
            friendsListener?.remove()
            invitesListener?.remove()
        feedbackAdminListener?.remove()
            val me = myUsernameRaw.trim().lowercase().replace("@", "")
            if (me.isBlank()) return
            friendsListener = firestore.collection("users").document(me).collection("friends")
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null) return@addSnapshotListener
                    val arr = JSONArray()
                    for (doc in snap.documents) {
                        val obj = JSONObject().apply {
                            put("username", doc.getString("username") ?: doc.id)
                            put("displayName", doc.getString("displayName") ?: doc.id)
                            put("totalKm", doc.getDouble("totalKm") ?: 0.0)
                            put("status", doc.getString("status") ?: "accepted")
                        }
                        arr.put(obj)
                    }
                    mainHandler.post {
                        webView.evaluateJavascript("window.onFriendsListUpdate && window.onFriendsListUpdate(" + JSONObject.quote(arr.toString()) + ");", null)
                    }
                }
            invitesListener = firestore.collection("users").document(me).collection("invites")
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null) return@addSnapshotListener
                    val arr = JSONArray()
                    val now = System.currentTimeMillis()
                    for (doc in snap.documents) {
                        val createdAt = doc.getLong("createdAt") ?: 0L
                        if (now - createdAt > 6 * 3600 * 1000L) continue
                        val obj = JSONObject().apply {
                            put("inviteId", doc.id)
                            put("fromUsername", doc.getString("fromUsername") ?: "")
                            put("fromName", doc.getString("fromName") ?: "")
                            put("roomCode", doc.getString("roomCode") ?: "")
                            put("distKm", doc.getDouble("distKm") ?: 0.0)
                            put("createdAt", createdAt)
                        }
                        arr.put(obj)
                    }
                    mainHandler.post {
                        webView.evaluateJavascript("window.onRideInvitesUpdate && window.onRideInvitesUpdate(" + JSONObject.quote(arr.toString()) + ");", null)
                    }
                }
        }

        @JavascriptInterface
        fun inviteFriendToRide(myUsernameRaw: String, myDisplayName: String, friendUsernameRaw: String, roomCode: String, distKm: Double) {
            val me = myUsernameRaw.trim().lowercase().replace("@", "")
            val friend = friendUsernameRaw.trim().lowercase().replace("@", "")
            val cleanCode = roomCode.trim()
            val caller = isCurrentNonAnonymousUser()
            if (caller == null || me.isBlank() || friend.isBlank() || cleanCode.length !in 10..32) {
                mainHandler.post {
                    webView.evaluateJavascript("window.showToast && window.showToast(" + JSONObject.quote("سجّل دخولك أولاً لإرسال دعوة رحلة صالحة") + ", 'info');", null)
                }
                return
            }
            val invite = hashMapOf(
                "fromUid" to caller.uid,
                "fromUsername" to me,
                "fromName" to cleanDisplayName(myDisplayName, me),
                "roomCode" to cleanCode,
                "distKm" to distKm,
                "createdAt" to System.currentTimeMillis()
            )
            firestore.collection("users").document(friend).collection("invites").document(me + "_" + cleanCode)
                .set(invite)
                .addOnSuccessListener {
                    mainHandler.post {
                        webView.evaluateJavascript("window.showToast && window.showToast(" + JSONObject.quote("تم إرسال دعوة الرحلة إلى @" + friend) + ", 'success');", null)
                    }
                }
        }

        @JavascriptInterface
        fun clearRideInvite(myUsernameRaw: String, inviteId: String) {
            val me = myUsernameRaw.trim().lowercase().replace("@", "")
            if (me.isBlank() || inviteId.isBlank()) return
            firestore.collection("users").document(me).collection("invites").document(inviteId).delete()
        }

        @JavascriptInterface
        fun updateUserStats(myUsernameRaw: String, totalKm: Double, totalRides: Long) {
            val me = myUsernameRaw.trim().lowercase().replace("@", "")
            if (me.isBlank() || totalKm < 0.0 || totalRides < 0L) return
            val ref = firestore.collection("users").document(me)
            ref.get().addOnSuccessListener { doc ->
                if (doc == null || !doc.exists()) return@addOnSuccessListener
                val curKm = doc.getDouble("totalKm") ?: 0.0
                val curRides = doc.getLong("totalRides") ?: 0L
                val safeKm = maxOf(curKm, minOf(totalKm, curKm + 300.0))
                val safeRides = maxOf(curRides, minOf(totalRides, curRides + 5L))
                if (safeKm > curKm || safeRides > curRides) {
                    ref.update("totalKm", safeKm, "totalRides", safeRides, "updatedAt", System.currentTimeMillis())
                }
            }
        }

        @JavascriptInterface
        fun createRideRoom(roomCode: String, hostName: String, routeJson: String) {
            val caller = isCurrentNonAnonymousUser()
            val cleanCode = roomCode.trim()
            if (caller == null) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onRideRoomError && window.onRideRoomError(" + JSONObject.quote("سجّل دخولك لإنشاء غرفة ركوب جماعية") + ");", null)
                }
                return
            }
            if (cleanCode.length !in 10..32) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onRideRoomError && window.onRideRoomError(" + JSONObject.quote("كود الغرفة غير صالح") + ");", null)
                }
                return
            }
            val now = System.currentTimeMillis()
            val data = hashMapOf(
                "roomCode" to cleanCode,
                "hostUid" to caller.uid,
                "hostName" to cleanDisplayName(hostName, "قائد الرحلة"),
                "memberUids" to listOf(caller.uid),
                "routeJson" to routeJson,
                "createdAt" to now,
                "expiresAtMs" to (now + 21_600_000L)
            )
            firestore.collection("rooms").document(cleanCode)
                .set(data)
                .addOnSuccessListener {
                    mainHandler.post {
                        webView.evaluateJavascript("window.onRideRoomCreated && window.onRideRoomCreated(" + JSONObject.quote(cleanCode) + ");", null)
                    }
                }
                .addOnFailureListener { e ->
                    val msg = e.localizedMessage ?: "تعذر إنشاء الغرفة، تأكد من تفعيل Firestore في Firebase"
                    mainHandler.post {
                        webView.evaluateJavascript("window.onRideRoomError && window.onRideRoomError(" + JSONObject.quote(msg) + ");", null)
                    }
                }
        }

        @JavascriptInterface
        fun joinRideRoom(roomCode: String) {
            val caller = isCurrentNonAnonymousUser()
            val cleanCode = roomCode.trim()
            if (caller == null) {
                mainHandler.post {
                    webView.evaluateJavascript("window.onRideRoomError && window.onRideRoomError(" + JSONObject.quote("سجّل دخولك للانضمام إلى الغرفة") + ");", null)
                }
                return
            }
            val roomRef = firestore.collection("rooms").document(cleanCode)
            roomRef.get()
                .addOnSuccessListener { doc ->
                    if (doc != null && doc.exists()) {
                        val exp = doc.getLong("expiresAtMs") ?: 0L
                        if (exp > 0L && System.currentTimeMillis() > exp) {
                            mainHandler.post {
                                webView.evaluateJavascript("window.onRideRoomError && window.onRideRoomError(" + JSONObject.quote("انتهت صلاحية هذه الغرفة") + ");", null)
                            }
                            return@addOnSuccessListener
                        }
                        val hostName = cleanDisplayName(doc.getString("hostName") ?: "صديق", "صديق")
                        val routeJson = doc.getString("routeJson") ?: ""
                        roomRef.update("memberUids", FieldValue.arrayUnion(caller.uid))
                            .addOnSuccessListener {
                                mainHandler.post {
                                    webView.evaluateJavascript(
                                        "window.onRideRoomJoined && window.onRideRoomJoined(" +
                                            JSONObject.quote(cleanCode) + "," +
                                            JSONObject.quote(hostName) + "," +
                                            JSONObject.quote(routeJson) + ");",
                                        null
                                    )
                                }
                            }
                            .addOnFailureListener { e ->
                                val msg = e.localizedMessage ?: "تعذر الانضمام للغرفة"
                                mainHandler.post {
                                    webView.evaluateJavascript("window.onRideRoomError && window.onRideRoomError(" + JSONObject.quote(msg) + ");", null)
                                }
                            }
                    } else {
                        mainHandler.post {
                            webView.evaluateJavascript("window.onRideRoomError && window.onRideRoomError(" + JSONObject.quote("لم يتم العثور على رحلة بهذا الكود") + ");", null)
                        }
                    }
                }
                .addOnFailureListener { e ->
                    val msg = e.localizedMessage ?: "تعذر الانضمام للرحلة"
                    mainHandler.post {
                        webView.evaluateJavascript("window.onRideRoomError && window.onRideRoomError(" + JSONObject.quote(msg) + ");", null)
                    }
                }
        }

        @JavascriptInterface
        fun updateMyRiderLocation(roomCode: String, riderId: String, riderName: String, lat: Double, lng: Double, bearing: Double, speedKmh: Double) {
            val caller = isCurrentNonAnonymousUser() ?: return
            val cleanCode = roomCode.trim()
            if (cleanCode.isBlank() || lat !in -90.0..90.0 || lng !in -180.0..180.0) return
            val payload = hashMapOf(
                "authUid" to caller.uid,
                "riderId" to caller.uid,
                "username" to riderId.trim().lowercase().replace("@", ""),
                "name" to cleanDisplayName(riderName, "دراج"),
                "lat" to lat,
                "lng" to lng,
                "bearing" to bearing,
                "speedKmh" to speedKmh,
                "updatedAt" to System.currentTimeMillis()
            )
            firestore.collection("rooms").document(cleanCode)
                .collection("riders").document(caller.uid)
                .set(payload)
        }

        @JavascriptInterface
        fun listenToRoomRiders(roomCode: String) {
            ridersListener?.remove()
            val cleanCode = roomCode.trim()
            if (cleanCode.isBlank()) return
            ridersListener = firestore.collection("rooms").document(cleanCode)
                .collection("riders")
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null) return@addSnapshotListener
                    val cutoff = System.currentTimeMillis() - 300_000L
                    val arr = JSONArray()
                    for (doc in snap.documents) {
                        val updatedAt = doc.getLong("updatedAt") ?: 0L
                        if (updatedAt > 0L && updatedAt < cutoff) continue
                        val obj = JSONObject()
                        obj.put("riderId", doc.getString("authUid") ?: doc.getString("riderId") ?: doc.id)
                        obj.put("username", doc.getString("username") ?: "")
                        obj.put("name", cleanDisplayName(doc.getString("name") ?: "صديق", "صديق"))
                        obj.put("lat", doc.getDouble("lat") ?: 0.0)
                        obj.put("lng", doc.getDouble("lng") ?: 0.0)
                        obj.put("bearing", doc.getDouble("bearing") ?: 0.0)
                        obj.put("speedKmh", doc.getDouble("speedKmh") ?: 0.0)
                        obj.put("updatedAt", updatedAt)
                        arr.put(obj)
                    }
                    val jsonStr = arr.toString()
                    mainHandler.post {
                        webView.evaluateJavascript("window.onFriendRidersUpdate && window.onFriendRidersUpdate(" + JSONObject.quote(jsonStr) + ");", null)
                    }
                }
        }

        @JavascriptInterface
        fun leaveRideRoom(roomCode: String, riderId: String) {
            ridersListener?.remove()
            ridersListener = null
            val cleanCode = roomCode.trim()
            val uid = firebaseAuth.currentUser?.uid ?: riderId.trim()
            if (cleanCode.isNotBlank() && uid.isNotBlank()) {
                firestore.collection("rooms").document(cleanCode)
                    .collection("riders").document(uid)
                    .delete()
            }
        }

        @JavascriptInterface
        fun logJsError(message: String, source: String, line: Int) {
            try {
                val cl = FirebaseCrashlytics.getInstance()
                cl.log("WebView JS Error at $source:$line -> $message")
                cl.recordException(RuntimeException("WebViewJS [$source:$line]: $message"))
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun shareText(title: String, text: String) {
            mainHandler.post {
                try {
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, title)
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    startActivity(Intent.createChooser(sendIntent, title.ifBlank { "مشاركة مدار" }))
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun shareAchievementImage(base64Png: String, caption: String) {
            mainHandler.post {
                try {
                    val clean = base64Png.substringAfter("base64,", base64Png)
                    val bytes = Base64.decode(clean, Base64.DEFAULT)
                    val outFile = File(cacheDir, "madar_achievement.png")
                    FileOutputStream(outFile).use { it.write(bytes) }
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", outFile)
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_TEXT, caption)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(sendIntent, "مشاركة إنجاز مدار"))
                } catch (_: Exception) {
                    shareText("إنجازي في مدار", caption)
                }
            }
        }

        // v8.6.87-beta: Direct save to device gallery/Pictures without opening Share sheet.
        @JavascriptInterface
        fun saveAchievementImage(base64Png: String, fileNameRaw: String): String {
            val safeNameBase = fileNameRaw
                .trim()
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .ifBlank { "madar-ride-${System.currentTimeMillis()}.png" }
            val safeName = if (safeNameBase.lowercase().endsWith(".png")) safeNameBase else "$safeNameBase.png"

            val bytes = try {
                val clean = base64Png.substringAfter("base64,", base64Png)
                val decoded = Base64.decode(clean, Base64.DEFAULT)
                if (decoded.isEmpty()) throw IllegalArgumentException("Empty PNG data")
                decoded
            } catch (e: Exception) {
                val err = JSONObject()
                    .put("ok", false)
                    .put("error", e.message ?: "تعذّر قراءة بيانات الصورة")
                    .toString()
                notifyWebSaveImageResult(err)
                return err
            }

            Thread {
                val resultJson = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Madar")
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                        }
                        val resolver = contentResolver
                        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("تعذّر إنشاء ملف الصورة في المعرض")
                        try {
                            resolver.openOutputStream(uri)?.use { out ->
                                out.write(bytes)
                                out.flush()
                            } ?: throw IllegalStateException("تعذّر فتح مجرى الكتابة للصورة")
                            val doneValues = ContentValues().apply {
                                put(MediaStore.Images.Media.IS_PENDING, 0)
                            }
                            resolver.update(uri, doneValues, null, null)
                        } catch (writeErr: Exception) {
                            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                            throw writeErr
                        }
                        JSONObject()
                            .put("ok", true)
                            .put("fileName", safeName)
                            .put("location", "Pictures/Madar/$safeName")
                            .put("uri", uri.toString())
                            .toString()
                    } else {
                        val publicDir = File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                            "Madar"
                        )
                        val canWritePublic = checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                        val targetDir = if (canWritePublic && (publicDir.exists() || publicDir.mkdirs())) {
                            publicDir
                        } else {
                            val appDir = File(getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: filesDir, "Madar")
                            if (!appDir.exists()) appDir.mkdirs()
                            appDir
                        }
                        val outFile = File(targetDir, safeName)
                        FileOutputStream(outFile).use { out ->
                            out.write(bytes)
                            out.flush()
                        }
                        val locLabel = if (targetDir == publicDir) "Pictures/Madar/$safeName" else "Android/data/$packageName/files/Pictures/Madar/$safeName"
                        JSONObject()
                            .put("ok", true)
                            .put("fileName", safeName)
                            .put("location", locLabel)
                            .put("uri", Uri.fromFile(outFile).toString())
                            .toString()
                    }
                } catch (e: Exception) {
                    JSONObject()
                        .put("ok", false)
                        .put("fileName", safeName)
                        .put("error", e.message ?: "تعذّر حفظ الصورة على الجهاز")
                        .toString()
                }
                notifyWebSaveImageResult(resultJson)
            }.start()

            return JSONObject()
                .put("ok", true)
                .put("pending", true)
                .put("fileName", safeName)
                .toString()
        }

        private fun notifyWebSaveImageResult(jsonPayload: String) {
            mainHandler.post {
                try {
                    val escaped = JSONObject.quote(jsonPayload)
                    webView.evaluateJavascript(
                        "window.__madarOnSaveImageResult && window.__madarOnSaveImageResult(JSON.parse($escaped));",
                        null
                    )
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun updateUserStatsEx(
            myUsernameRaw: String,
            totalKm: Double,
            totalRides: Long,
            weekKm: Double,
            monthKm: Double,
            longestKm: Double,
            weekKey: String,
            monthKey: String,
            showInLeaderboard: Boolean
        ) {
            val me = myUsernameRaw.trim().lowercase().replace("@", "")
            if (me.isBlank()) return
            ensureAuthSession {
                val updates = hashMapOf<String, Any>(
                    "totalKm" to totalKm,
                    "totalRides" to totalRides,
                    "weekKm" to weekKm,
                    "monthKm" to monthKm,
                    "longestKm" to longestKm,
                    "weekKey" to weekKey,
                    "monthKey" to monthKey,
                    "showInLeaderboard" to showInLeaderboard,
                    "updatedAt" to System.currentTimeMillis()
                )
                firestore.collection("users").document(me).update(updates)
            }
        }

        @JavascriptInterface
        fun setLeaderboardVisibility(myUsernameRaw: String, visible: Boolean) {
            val me = myUsernameRaw.trim().lowercase().replace("@", "")
            if (me.isBlank()) return
            ensureAuthSession {
                firestore.collection("users").document(me)
                    .update("showInLeaderboard", visible, "updatedAt", System.currentTimeMillis())
                    .addOnSuccessListener {
                        mainHandler.post {
                            val msg = if (visible) "تم تفعيل ظهورك في المتصدرين العامين" else "تم إخفاء ظهورك من المتصدرين العامين"
                            webView.evaluateJavascript("window.onLeaderboardVisibilitySaved && window.onLeaderboardVisibilitySaved(true, " + JSONObject.quote(msg) + ");", null)
                        }
                    }
                    .addOnFailureListener {
                        mainHandler.post {
                            webView.evaluateJavascript("window.onLeaderboardVisibilitySaved && window.onLeaderboardVisibilitySaved(false, " + JSONObject.quote("تعذر حفظ إعداد الخصوصية") + ");", null)
                        }
                    }
            }
        }

        @JavascriptInterface
        fun fetchPublicLeaderboardPage(myUsernameRaw: String, period: String, metric: String, curWeekKey: String, curMonthKey: String, page: Int, pageSize: Int) {
            fetchPublicLeaderboardInternal(myUsernameRaw, period, metric, curWeekKey, curMonthKey, page.coerceAtLeast(1), pageSize.coerceIn(1, 50))
        }

        @JavascriptInterface
        fun fetchPublicLeaderboard(myUsernameRaw: String, period: String, metric: String, curWeekKey: String, curMonthKey: String) {
            fetchPublicLeaderboardInternal(myUsernameRaw, period, metric, curWeekKey, curMonthKey, 1, 20)
        }

        private fun fetchPublicLeaderboardInternal(myUsernameRaw: String, period: String, metric: String, curWeekKey: String, curMonthKey: String, page: Int, pageSize: Int) {
            val me = myUsernameRaw.trim().lowercase().replace("@", "")
            ensureAuthSession {
                firestore.collection("users")
                    .limit(200)
                    .get()
                    .addOnSuccessListener { snap ->
                        val rows = mutableListOf<Pair<Double, JSONObject>>()
                        var myRowObj: JSONObject? = null
                        for (doc in snap.documents) {
                            val uname = (doc.getString("username") ?: doc.id).lowercase()
                            val isBanned = doc.getBoolean("banned") ?: false
                            if (isBanned) continue
                            val hiddenAdmin = doc.getBoolean("hiddenFromLeaderboard") ?: false
                            val show = (doc.getBoolean("showInLeaderboard") ?: true) && !hiddenAdmin
                            val isMe = uname == me
                            if (!show && !isMe) continue

                            val tKm = doc.getDouble("totalKm") ?: 0.0
                            val tRides = doc.getLong("totalRides") ?: 0L
                            val lKm = doc.getDouble("longestKm") ?: 0.0
                            val docWeekKey = doc.getString("weekKey") ?: ""
                            val docMonthKey = doc.getString("monthKey") ?: ""
                            val wKm = if (docWeekKey == curWeekKey) (doc.getDouble("weekKm") ?: 0.0) else 0.0
                            val mKm = if (docMonthKey == curMonthKey) (doc.getDouble("monthKm") ?: 0.0) else 0.0

                            val displayKm = when (period) {
                                "week" -> wKm
                                "month" -> mKm
                                else -> tKm
                            }
                            val scoreVal = when (metric) {
                                "rides" -> tRides.toDouble()
                                "longest" -> lKm
                                else -> displayKm
                            }

                            val obj = JSONObject().apply {
                                put("username", uname)
                                put("displayName", doc.getString("displayName") ?: uname)
                                put("totalKm", tKm)
                                put("weekKm", wKm)
                                put("monthKm", mKm)
                                put("displayKm", displayKm)
                                put("totalRides", tRides)
                                put("longestKm", lKm)
                                put("isMe", isMe)
                                put("role", doc.getString("role") ?: "user")
                                put("hiddenPublic", !show)
                            }
                            if (show) {
                                rows.add(Pair(scoreVal, obj))
                            }
                            if (isMe) {
                                myRowObj = obj
                            }
                        }
                        rows.sortByDescending { it.first }
                        val topArr = JSONArray()
                        var myRank = -1
                        val startIdx = (page - 1) * pageSize
                        val endIdx = startIdx + pageSize
                        val totalPages = ((rows.size + pageSize - 1) / pageSize).coerceAtLeast(1)
                        for ((idx, pair) in rows.withIndex()) {
                            val obj = pair.second
                            obj.put("rank", idx + 1)
                            if (obj.optBoolean("isMe", false)) myRank = idx + 1
                            if (idx in startIdx until endIdx) topArr.put(obj)
                        }
                        val result = JSONObject().apply {
                            put("top", topArr)
                            put("myRank", myRank)
                            put("totalCount", rows.size)
                            put("page", page)
                            put("pageSize", pageSize)
                            put("totalPages", totalPages)
                            put("paged", true)
                            if (myRowObj != null) {
                                myRowObj!!.put("rank", myRank)
                                put("me", myRowObj)
                            }
                        }
                        mainHandler.post {
                            webView.evaluateJavascript("window.onLeaderboardLoaded && window.onLeaderboardLoaded(" + JSONObject.quote(result.toString()) + ");", null)
                        }
                    }
                    .addOnFailureListener { e ->
                        mainHandler.post {
                            webView.evaluateJavascript("window.onLeaderboardError && window.onLeaderboardError(" + JSONObject.quote(e.localizedMessage ?: "تعذر تحميل المتصدرين") + ");", null)
                        }
                    }
            }
        }

        @JavascriptInterface
        fun sendFriendChallenge(myUsernameRaw: String, myDisplayName: String, targetUsernameRaw: String, targetKm: Double, weekKey: String, myWeekKm: Double) {
            val me = myUsernameRaw.trim().lowercase().replace("@", "")
            val target = targetUsernameRaw.trim().lowercase().replace("@", "")
            if (me.isBlank() || target.isBlank() || me == target) return
            ensureAuthSession {
                val now = System.currentTimeMillis()
                val myUpdate = hashMapOf<String, Any>(
                    "challengeTargetKm" to targetKm,
                    "challengeWeekKey" to weekKey,
                    "challengeStatus" to "sent",
                    "challengeFrom" to me,
                    "challengeMyKm" to myWeekKm,
                    "challengeUpdatedAt" to now
                )
                val targetUpdate = hashMapOf<String, Any>(
                    "challengeTargetKm" to targetKm,
                    "challengeWeekKey" to weekKey,
                    "challengeStatus" to "pending",
                    "challengeFrom" to me,
                    "challengeFriendKm" to myWeekKm,
                    "challengeUpdatedAt" to now
                )
                firestore.collection("users").document(me).collection("friends").document(target)
                    .set(myUpdate, SetOptions.merge())
                firestore.collection("users").document(target).collection("friends").document(me)
                    .set(targetUpdate, SetOptions.merge())
                    .addOnSuccessListener {
                        mainHandler.post {
                            webView.evaluateJavascript("window.onChallengeActionDone && window.onChallengeActionDone(true, " + JSONObject.quote("تم إرسال تحدي ${targetKm.toInt()} كم إلى @$target!") + ");", null)
                        }
                    }
            }
        }

        @JavascriptInterface
        fun respondFriendChallenge(myUsernameRaw: String, friendUsernameRaw: String, accept: Boolean, myWeekKm: Double) {
            val me = myUsernameRaw.trim().lowercase().replace("@", "")
            val friend = friendUsernameRaw.trim().lowercase().replace("@", "")
            if (me.isBlank() || friend.isBlank()) return
            ensureAuthSession {
                val status = if (accept) "active" else "declined"
                val myUpdate = hashMapOf<String, Any>(
                    "challengeStatus" to status,
                    "challengeMyKm" to myWeekKm,
                    "challengeUpdatedAt" to System.currentTimeMillis()
                )
                val friendUpdate = hashMapOf<String, Any>(
                    "challengeStatus" to status,
                    "challengeFriendKm" to myWeekKm,
                    "challengeUpdatedAt" to System.currentTimeMillis()
                )
                firestore.collection("users").document(me).collection("friends").document(friend)
                    .set(myUpdate, SetOptions.merge())
                firestore.collection("users").document(friend).collection("friends").document(me)
                    .set(friendUpdate, SetOptions.merge())
                    .addOnSuccessListener {
                        mainHandler.post {
                            val msg = if (accept) "تم قبول التحدي! بالتوفيق 🚴" else "تم رفض التحدي"
                            webView.evaluateJavascript("window.onChallengeActionDone && window.onChallengeActionDone(true, " + JSONObject.quote(msg) + ");", null)
                        }
                    }
            }
        }

        @JavascriptInterface
        fun checkAdminAndAnnouncement(myUsernameRaw: String) {
            val uname = myUsernameRaw.trim().lowercase().replace("@", "")
            ensureAuthSession { uid ->
                firestore.collection("announcements").document("current").get()
                    .addOnSuccessListener { ann ->
                        if (ann != null && ann.exists() && (ann.getBoolean("active") == true)) {
                            val exp = ann.getLong("expiresAt") ?: 0L
                            if (exp == 0L || System.currentTimeMillis() < exp) {
                                val obj = JSONObject().apply {
                                    put("id", ann.getString("id") ?: ann.getLong("updatedAt")?.toString() ?: "1")
                                    put("text", ann.getString("text") ?: "")
                                    put("link", ann.getString("link") ?: "")
                                }
                                mainHandler.post {
                                    webView.evaluateJavascript("window.onAnnouncementLoaded && window.onAnnouncementLoaded(" + JSONObject.quote(obj.toString()) + ");", null)
                                }
                            }
                        }
                    }

                if (uid.isBlank() || uname.isBlank()) {
                    mainHandler.post { webView.evaluateJavascript("window.onOwnerVerified && window.onOwnerVerified(false);", null) }
                    return@ensureAuthSession
                }
                val applyOwnerResult = { isAdminUid: Boolean ->
                        isVerifiedOwner = isAdminUid
                        ownerPrefs.edit().putBoolean("is_owner", isAdminUid).apply()
                        if (isAdminUid) {
                            firestore.collection("users").document(uname).update("role", "owner", "authUid", uid)
                            startOwnerFeedbackListener()
                        } else {
                            stopOwnerFeedbackListener()
                        }
                        mainHandler.post {
                            webView.evaluateJavascript("window.onOwnerVerified && window.onOwnerVerified(" + isAdminUid + ");", null)
                            if (isAdminUid && pendingOpenAdminFeedback) {
                                val rid = pendingHighlightRideId
                                pendingOpenAdminFeedback = false
                                pendingHighlightRideId = ""
                                webView.evaluateJavascript("window.openAdminFeedbackSection && window.openAdminFeedbackSection(" + JSONObject.quote(rid) + ");", null)
                            }
                        }
                }
                // 8.5 marker admins/{uid}; legacy config/admins fallback
                // until marker doc is created and new rules are published.
                // 8.6.65: username_v1 migration creates a NEW Auth uid and
                // deletes the old email account, so config/admins still
                // holds the dead uid and the owner panel vanished. The
                // users/{uname} doc keeps role=owner (rules forbid
                // self-setting role) and its authUid was transferred only
                // by the previous owner, so role+authUid match is proof.
                // Self-heal: re-add the new uid to config/admins and the
                // marker doc (succeeds once the 8.6.65 rules publish;
                // silently refused before that, panel still shows).
                val ownerDocFallback = {
                    firestore.collection("users").document(uname).get()
                        .addOnSuccessListener { doc ->
                            val proven = doc != null && doc.exists() &&
                                doc.getString("role") == "owner" &&
                                doc.getString("authUid") == uid
                            if (proven) {
                                firestore.collection("admins").document(uid)
                                    .set(hashMapOf("username" to uname, "restoredAt" to System.currentTimeMillis()))
                                firestore.collection("config").document("admins")
                                    .update("uids", com.google.firebase.firestore.FieldValue.arrayUnion(uid))
                            }
                            applyOwnerResult(proven)
                        }
                        .addOnFailureListener { applyOwnerResult(false) }
                }
                firestore.collection("admins").document(uid).get()
                    .addOnSuccessListener { marker ->
                        if (marker != null && marker.exists()) {
                            applyOwnerResult(true)
                        } else {
                            firestore.collection("config").document("admins").get()
                                .addOnSuccessListener { cfg ->
                                    val uidsList = (cfg.get("uids") as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()
                                    if (uidsList.contains(uid) || cfg.getBoolean(uid) == true) {
                                        applyOwnerResult(true)
                                    } else {
                                        ownerDocFallback()
                                    }
                                }
                                .addOnFailureListener { ownerDocFallback() }
                        }
                    }
                    .addOnFailureListener { ownerDocFallback() }
            }
        }

        private fun writeAdminLog(adminUsername: String, action: String, target: String, details: String) {
            val uid = firebaseAuth.currentUser?.uid ?: ""
            val log = hashMapOf(
                "adminUid" to uid,
                "adminUsername" to adminUsername,
                "action" to action,
                "target" to target,
                "details" to details,
                "createdAt" to System.currentTimeMillis()
            )
            firestore.collection("adminLogs").add(log)
        }

        @JavascriptInterface
        fun fetchAdminDashboard(adminUsernameRaw: String, searchQueryRaw: String) {
            val adminUname = adminUsernameRaw.trim().lowercase().replace("@", "")
            val q = searchQueryRaw.trim().lowercase().replace("@", "")
            ensureAuthSession {
                firestore.collection("users").limit(300).get()
                    .addOnSuccessListener { snap ->
                        val now = System.currentTimeMillis()
                        val dayAgo = now - 24L * 3600L * 1000L
                        val weekAgo = now - 7L * 24L * 3600L * 1000L
                        var totalUsers = 0
                        var newToday = 0
                        var newWeek = 0
                        var sumRides = 0L
                        var sumKm = 0.0
                        val userItems = mutableListOf<Pair<Long, JSONObject>>()

                        for (doc in snap.documents) {
                            totalUsers++
                            val cAt = doc.getLong("createdAt") ?: 0L
                            val uAt = doc.getLong("updatedAt") ?: cAt
                            if (cAt >= dayAgo) newToday++
                            if (cAt >= weekAgo) newWeek++
                            val rides = doc.getLong("totalRides") ?: 0L
                            val km = doc.getDouble("totalKm") ?: 0.0
                            sumRides += rides
                            sumKm += km

                            val uname = (doc.getString("username") ?: doc.id).lowercase()
                            val dname = doc.getString("displayName") ?: uname
                            if (q.isNotBlank() && !uname.contains(q) && !dname.lowercase().contains(q)) continue

                            val obj = JSONObject().apply {
                                put("username", uname)
                                put("displayName", dname)
                                put("role", doc.getString("role") ?: "user")
                                put("totalKm", km)
                                put("totalRides", rides)
                                put("createdAt", cAt)
                                put("updatedAt", uAt)
                                put("banned", doc.getBoolean("banned") ?: false)
                                put("hiddenFromLeaderboard", doc.getBoolean("hiddenFromLeaderboard") ?: false)
                            }
                            userItems.add(Pair(uAt, obj))
                        }
                        userItems.sortByDescending { it.first }
                        val usersArr = JSONArray()
                        userItems.take(40).forEach { usersArr.put(it.second) }

                        firestore.collection("rooms").limit(30).get()
                            .addOnSuccessListener { roomsSnap ->
                                val roomsArr = JSONArray()
                                for (r in roomsSnap.documents) {
                                    roomsArr.put(JSONObject().apply {
                                        put("roomCode", r.id)
                                        put("hostName", r.getString("hostName") ?: "")
                                        put("createdAt", r.getLong("createdAt") ?: 0L)
                                    })
                                }
                                firestore.collection("adminLogs").limit(50).get()
                                    .addOnSuccessListener { logsSnap ->
                                        val logPairs = logsSnap.documents.map { l ->
                                            val ts = l.getLong("createdAt") ?: 0L
                                            Pair(ts, JSONObject().apply {
                                                put("action", l.getString("action") ?: "")
                                                put("target", l.getString("target") ?: "")
                                                put("details", l.getString("details") ?: "")
                                                put("adminUsername", l.getString("adminUsername") ?: adminUname)
                                                put("createdAt", ts)
                                            })
                                        }.sortedByDescending { it.first }.take(15)
                                        val logsArr = JSONArray()
                                        logPairs.forEach { logsArr.put(it.second) }

                                        val out = JSONObject().apply {
                                            put("totalUsers", totalUsers)
                                            put("newToday", newToday)
                                            put("newWeek", newWeek)
                                            put("sumRides", sumRides)
                                            put("sumKm", sumKm)
                                            put("activeRoomsCount", roomsSnap.size())
                                            put("users", usersArr)
                                            put("rooms", roomsArr)
                                            put("logs", logsArr)
                                        }
                                        mainHandler.post {
                                            webView.evaluateJavascript("window.onAdminDashboardLoaded && window.onAdminDashboardLoaded(" + JSONObject.quote(out.toString()) + ");", null)
                                        }
                                    }
                            }
                    }
                    .addOnFailureListener { e ->
                        mainHandler.post {
                            webView.evaluateJavascript("window.onAdminActionResult && window.onAdminActionResult(false, " + JSONObject.quote(e.localizedMessage ?: "تعذر تحميل لوحة الإدارة") + ");", null)
                        }
                    }
            }
        }

        @JavascriptInterface
        fun adminToggleHideLeaderboard(adminUsernameRaw: String, targetUsernameRaw: String, hide: Boolean) {
            val admin = adminUsernameRaw.trim().lowercase().replace("@", "")
            val target = targetUsernameRaw.trim().lowercase().replace("@", "")
            if (target.isBlank()) return
            firestore.collection("users").document(target)
                .update("hiddenFromLeaderboard", hide)
                .addOnSuccessListener {
                    writeAdminLog(admin, if (hide) "hide_leaderboard" else "unhide_leaderboard", target, if (hide) "إخفاء من المتصدرين" else "إظهار في المتصدرين")
                    mainHandler.post {
                        val msg = if (hide) "تم إخفاء @$target من المتصدرين" else "تم إظهار @$target في المتصدرين"
                        webView.evaluateJavascript("window.onAdminActionResult && window.onAdminActionResult(true, " + JSONObject.quote(msg) + ");", null)
                    }
                }
                .addOnFailureListener { e ->
                    mainHandler.post {
                        webView.evaluateJavascript("window.onAdminActionResult && window.onAdminActionResult(false, " + JSONObject.quote(e.localizedMessage ?: "غير مصرح") + ");", null)
                    }
                }
        }

        @JavascriptInterface
        fun adminToggleBanUser(adminUsernameRaw: String, targetUsernameRaw: String, ban: Boolean) {
            val admin = adminUsernameRaw.trim().lowercase().replace("@", "")
            val target = targetUsernameRaw.trim().lowercase().replace("@", "")
            if (target.isBlank() || target == admin) return
            firestore.collection("users").document(target)
                .update("banned", ban)
                .addOnSuccessListener {
                    writeAdminLog(admin, if (ban) "ban_user" else "unban_user", target, if (ban) "حظر الحساب" else "فك حظر الحساب")
                    mainHandler.post {
                        val msg = if (ban) "تم حظر @$target" else "تم فك الحظر عن @$target"
                        webView.evaluateJavascript("window.onAdminActionResult && window.onAdminActionResult(true, " + JSONObject.quote(msg) + ");", null)
                    }
                }
                .addOnFailureListener { e ->
                    mainHandler.post {
                        webView.evaluateJavascript("window.onAdminActionResult && window.onAdminActionResult(false, " + JSONObject.quote(e.localizedMessage ?: "غير مصرح") + ");", null)
                    }
                }
        }

        @JavascriptInterface
        fun adminDeleteRoom(adminUsernameRaw: String, roomCode: String) {
            val admin = adminUsernameRaw.trim().lowercase().replace("@", "")
            if (roomCode.isBlank()) return
            firestore.collection("rooms").document(roomCode).delete()
                .addOnSuccessListener {
                    writeAdminLog(admin, "delete_room", roomCode, "حذف غرفة رحلة")
                    mainHandler.post {
                        webView.evaluateJavascript("window.onAdminActionResult && window.onAdminActionResult(true, " + JSONObject.quote("تم حذف الغرفة $roomCode") + ");", null)
                    }
                }
                .addOnFailureListener { e ->
                    mainHandler.post {
                        webView.evaluateJavascript("window.onAdminActionResult && window.onAdminActionResult(false, " + JSONObject.quote(e.localizedMessage ?: "غير مصرح") + ");", null)
                    }
                }
        }

        @JavascriptInterface
        fun adminPublishAnnouncement(adminUsernameRaw: String, text: String, link: String, daysValid: Int) {
            val admin = adminUsernameRaw.trim().lowercase().replace("@", "")
            val cleanText = text.trim()
            val now = System.currentTimeMillis()
            val exp = if (daysValid > 0) now + daysValid * 24L * 3600L * 1000L else 0L
            val active = cleanText.isNotEmpty()
            val data = hashMapOf(
                "id" to now.toString(),
                "text" to cleanText,
                "link" to link.trim(),
                "active" to active,
                "expiresAt" to exp,
                "updatedAt" to now,
                "updatedBy" to admin
            )
            firestore.collection("announcements").document("current").set(data)
                .addOnSuccessListener {
                    writeAdminLog(admin, if (active) "publish_announcement" else "clear_announcement", "announcements/current", cleanText.take(80))
                    mainHandler.post {
                        val msg = if (active) "تم نشر الإعلان العام لجميع المستخدمين" else "تم إيقاف الإعلان العام"
                        webView.evaluateJavascript("window.onAdminActionResult && window.onAdminActionResult(true, " + JSONObject.quote(msg) + ");", null)
                    }
                }
                .addOnFailureListener { e ->
                    mainHandler.post {
                        webView.evaluateJavascript("window.onAdminActionResult && window.onAdminActionResult(false, " + JSONObject.quote(e.localizedMessage ?: "غير مصرح بنشر الإعلان") + ");", null)
                    }
                }
        }

        @JavascriptInterface
        fun submitRideFeedback(payloadJson: String) {
            ensureAuthSession { uid ->
                try {
                    val j = JSONObject(payloadJson)
                    val rideId = j.optString("rideId", "").trim()
                    if (rideId.isBlank()) return@ensureAuthSession
                    val uname = j.optString("username", "").trim().lowercase().replace("@", "").ifBlank { "guest_$uid" }
                    val tagsArr = j.optJSONArray("quickTags")
                    val tagsList = mutableListOf<String>()
                    if (tagsArr != null) {
                        for (i in 0 until minOf(tagsArr.length(), 10)) {
                            val t = tagsArr.optString(i, "").trim()
                            if (t.isNotEmpty()) tagsList.add(t)
                        }
                    }
                    val noteRaw = j.optString("note", "").trim()
                    val cleanNote = noteRaw.replace(Regex("https?://\\S+"), "[رابط محذوف]").take(500)
                    val data = hashMapOf<String, Any>(
                        "rideId" to rideId,
                        "username" to uname,
                        "authUid" to uid,
                        "createdAt" to System.currentTimeMillis(),
                        "requestedDistanceKm" to j.optDouble("requestedDistanceKm", 0.0),
                        "actualDistanceKm" to j.optDouble("actualDistanceKm", 0.0),
                        "durationSec" to j.optLong("durationSec", 0L),
                        "avgSpeedKmh" to j.optDouble("avgSpeedKmh", 0.0),
                        "maxSpeedKmh" to j.optDouble("maxSpeedKmh", 0.0),
                        "overallRating" to j.optInt("overallRating", 5).coerceIn(1, 5),
                        "safetyRating" to j.optInt("safetyRating", 0).coerceIn(0, 5),
                        "distanceAccuracyRating" to j.optInt("distanceAccuracyRating", 0).coerceIn(0, 5),
                        "sceneryRating" to j.optInt("sceneryRating", 0).coerceIn(0, 5),
                        "difficulty" to j.optString("difficulty", ""),
                        "quickTags" to tagsList,
                        "note" to cleanNote,
                        "allowRouteImprovement" to j.optBoolean("allowRouteImprovement", true),
                        "appVersion" to try { packageManager.getPackageInfo(packageName, 0).versionName ?: "7.3" } catch (_: Exception) { "7.3" },
                        "reviewed" to false
                    )
                    firestore.collection("users").document(uname)
                        .collection("rideFeedback").document(rideId)
                        .set(data)
                        .addOnSuccessListener {
                            mainHandler.post {
                                webView.evaluateJavascript("window.onRideFeedbackSaved && window.onRideFeedbackSaved(true, " + JSONObject.quote(rideId) + ");", null)
                            }
                        }
                        .addOnFailureListener { e ->
                            mainHandler.post {
                                webView.evaluateJavascript("window.onRideFeedbackSaved && window.onRideFeedbackSaved(false, " + JSONObject.quote(e.localizedMessage ?: "تعذر حفظ التقييم") + ");", null)
                            }
                        }
                } catch (_: Exception) {
                    mainHandler.post {
                        webView.evaluateJavascript("window.onRideFeedbackSaved && window.onRideFeedbackSaved(false, " + JSONObject.quote("بيانات غير صالحة") + ");", null)
                    }
                }
            }
        }

        @JavascriptInterface
        fun fetchAdminFeedbacks() {
            ensureAuthSession {
                firestore.collectionGroup("rideFeedback").limit(200).get()
                    .addOnSuccessListener { snap ->
                        var count = 0
                        var sumOverall = 0.0
                        var sumSafety = 0.0
                        var cntSafety = 0
                        var sumDist = 0.0
                        var cntDist = 0
                        var notesCount = 0
                        val posTags = mutableMapOf<String, Int>()
                        val negTags = mutableMapOf<String, Int>()
                        val negSet = setOf("شارع مزدحم", "طريق غير آمن", "مسافة غير دقيقة", "منعطفات كثيرة", "طريق مغلق أو غير مناسب", "إرشادات غير واضحة")
                        val items = mutableListOf<Pair<Long, JSONObject>>()

                        for (doc in snap.documents) {
                            count++
                            val ov = (doc.getLong("overallRating") ?: 5L).toInt()
                            val sf = (doc.getLong("safetyRating") ?: 0L).toInt()
                            val da = (doc.getLong("distanceAccuracyRating") ?: 0L).toInt()
                            sumOverall += ov
                            if (sf > 0) { sumSafety += sf; cntSafety++ }
                            if (da > 0) { sumDist += da; cntDist++ }

                            val note = doc.getString("note") ?: ""
                            if (note.isNotBlank()) notesCount++

                            val tags = (doc.get("quickTags") as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()
                            for (t in tags) {
                                if (negSet.contains(t)) negTags[t] = (negTags[t] ?: 0) + 1
                                else posTags[t] = (posTags[t] ?: 0) + 1
                            }

                            val ts = doc.getLong("createdAt") ?: 0L
                            val obj = JSONObject().apply {
                                put("rideId", doc.id)
                                put("username", doc.getString("username") ?: "")
                                put("actualDistanceKm", doc.getDouble("actualDistanceKm") ?: 0.0)
                                put("overallRating", ov)
                                put("safetyRating", sf)
                                put("note", note)
                                put("quickTags", JSONArray(tags))
                                put("reviewed", doc.getBoolean("reviewed") ?: false)
                                put("createdAt", ts)
                                put("docPath", doc.reference.path)
                            }
                            items.add(Pair(ts, obj))
                        }
                        items.sortByDescending { it.first }
                        val notesArr = JSONArray()
                        items.take(30).forEach { notesArr.put(it.second) }

                        val topPos = JSONArray(posTags.entries.sortedByDescending { it.value }.take(4).map { "${it.key} (${it.value})" })
                        val topNeg = JSONArray(negTags.entries.sortedByDescending { it.value }.take(4).map { "${it.key} (${it.value})" })

                        val out = JSONObject().apply {
                            put("count", count)
                            put("notesCount", notesCount)
                            put("avgOverall", if (count > 0) sumOverall / count else 0.0)
                            put("avgSafety", if (cntSafety > 0) sumSafety / cntSafety else 0.0)
                            put("avgDistAcc", if (cntDist > 0) sumDist / cntDist else 0.0)
                            put("topPos", topPos)
                            put("topNeg", topNeg)
                            put("items", notesArr)
                        }
                        mainHandler.post {
                            webView.evaluateJavascript("window.onAdminFeedbacksLoaded && window.onAdminFeedbacksLoaded(" + JSONObject.quote(out.toString()) + ");", null)
                        }
                    }
            }
        }

        @JavascriptInterface
        fun adminMarkFeedbackReviewed(adminUsernameRaw: String, docPath: String) {
            val admin = adminUsernameRaw.trim().lowercase().replace("@", "")
            if (docPath.isBlank()) return
            firestore.document(docPath).update("reviewed", true, "reviewedAt", System.currentTimeMillis())
                .addOnSuccessListener {
                    writeAdminLog(admin, "review_feedback", docPath, "تمت مراجعة تقييم رحلة")
                    mainHandler.post {
                        webView.evaluateJavascript("window.onAdminActionResult && window.onAdminActionResult(true, " + JSONObject.quote("تم وضع علامة تمت المراجعة ✅") + ");", null)
                    }
                }
        }

        @JavascriptInterface
        fun getOwnerNotifSettings(): String {
            val obj = JSONObject().apply {
                put("notifyNewFeedback", ownerPrefs.getBoolean("notify_new_feedback", true))
                put("notifyShowNoteSnippet", ownerPrefs.getBoolean("notify_show_snippet", true))
            }
            return obj.toString()
        }

        @JavascriptInterface
        fun saveOwnerNotifSettings(notifyNew: Boolean, showSnippet: Boolean) {
            ownerPrefs.edit()
                .putBoolean("notify_new_feedback", notifyNew)
                .putBoolean("notify_show_snippet", showSnippet)
                .apply()
        }

        @JavascriptInterface
        fun sendTestOwnerFeedbackNotification() {
            if (!isVerifiedOwner) return
            val obj = JSONObject().apply {
                put("rideId", "test_ride")
                put("username", "darrag_test")
                put("overallRating", 5)
                put("safetyRating", 5)
                put("noteSnippet", "إشعار تجريبي للتأكد من عمل تنبيهات تقييمات مدار بنجاح")
                put("isTest", true)
            }
            mainHandler.post {
                webView.evaluateJavascript("window.onNewRideFeedbackAlert && window.onNewRideFeedbackAlert(" + JSONObject.quote(obj.toString()) + ");", null)
            }
            showOwnerFeedbackNotification(
                "تقييم رحلة جديد في مدار ⭐",
                "@darrag_test قيّم رحلته 5/5 • إشعار تجريبي",
                "test_ride"
            )
        }

        @JavascriptInterface
        fun logoutOwnerCleanup() {
            // v8.6.49-beta: kept for older cached pages; now performs the
            // full logout (listeners + Firebase sign-out), not owner-only.
            logoutUser()
        }

        @JavascriptInterface
        fun logoutUser() {
            // v8.6.49-beta: real logout. Stop every per-user listener so no
            // friends/invites/room/owner data keeps flowing to the page,
            // clear owner state, then end the Firebase session and start a
            // fresh anonymous guest session so the next user on this device
            // never inherits the previous identity.
            friendsListener?.remove(); friendsListener = null
            invitesListener?.remove(); invitesListener = null
            ridersListener?.remove(); ridersListener = null
            isVerifiedOwner = false
            ownerPrefs.edit().putBoolean("is_owner", false).apply()
            stopOwnerFeedbackListener()
            try {
                firebaseAuth.signOut()
                firebaseAuth.signInAnonymously()
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun getAppVersion(): String {
            return try {
                packageManager.getPackageInfo(packageName, 0).versionName ?: "5.0"
            } catch (_: Exception) {
                "5.0"
            }
        }

        // ===== v8.6.83-beta: Background active-ride Foreground Service & on-demand permissions =====
        @JavascriptInterface
        fun startRideForegroundService(title: String, subtitle: String): Boolean {
            val hasLoc = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!hasLoc) {
                mainHandler.post {
                    webView.evaluateJavascript("window.__madarOnPermissionResult && window.__madarOnPermissionResult('location', false);", null)
                }
                return false
            }
            return try {
                val intent = Intent(this@MainActivity, RideTrackingService::class.java).apply {
                    action = RideTrackingService.ACTION_START
                    putExtra(RideTrackingService.EXTRA_TITLE, title.ifBlank { "مدار — رحلة جارية" })
                    putExtra(RideTrackingService.EXTRA_SUBTITLE, subtitle.ifBlank { "التتبّع والتوجيه يعملان في الخلفية" })
                }
                ContextCompat.startForegroundService(this@MainActivity, intent)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun updateRideForegroundNotification(distanceKm: String, durationText: String): Boolean {
            if (!RideTrackingService.isRunning) return false
            return try {
                val intent = Intent(this@MainActivity, RideTrackingService::class.java).apply {
                    action = RideTrackingService.ACTION_UPDATE
                    putExtra(RideTrackingService.EXTRA_DISTANCE_KM, distanceKm)
                    putExtra(RideTrackingService.EXTRA_DURATION_TEXT, durationText)
                }
                startService(intent)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun stopRideForegroundService(): Boolean {
            return try {
                if (RideTrackingService.isRunning) {
                    val intent = Intent(this@MainActivity, RideTrackingService::class.java).apply {
                        action = RideTrackingService.ACTION_STOP
                    }
                    startService(intent)
                } else {
                    stopService(Intent(this@MainActivity, RideTrackingService::class.java))
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun isRideForegroundServiceRunning(): Boolean = RideTrackingService.isRunning

        @JavascriptInterface
        fun getBackgroundRideSnapshot(): String = RideTrackingService.snapshotJson()

        @JavascriptInterface
        fun requestNotificationPermissionWithRationale(): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                mainHandler.post {
                    webView.evaluateJavascript("window.__madarOnPermissionResult && window.__madarOnPermissionResult('notification', true);", null)
                }
                return true
            }
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                mainHandler.post {
                    webView.evaluateJavascript("window.__madarOnPermissionResult && window.__madarOnPermissionResult('notification', true);", null)
                }
                return true
            }
            mainHandler.post {
                try {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("تفعيل إشعارات مدار")
                        .setMessage("نحتاج إذن الإشعارات لإظهار تنبيهات البلاغات والرحلة وإشعار التتبّع الدائم أثناء تشغيل الرحلة في الخلفية. يمكنك رفض الإذن وسيستمر التطبيق بالعمل.")
                        .setPositiveButton("السماح") { _, _ ->
                            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1002)
                        }
                        .setNegativeButton("ليس الآن") { _, _ ->
                            webView.evaluateJavascript("window.__madarOnPermissionResult && window.__madarOnPermissionResult('notification', false);", null)
                        }
                        .show()
                } catch (_: Exception) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1002)
                }
            }
            return false
        }

        @JavascriptInterface
        fun requestBackgroundLocationPermission(): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                return true
            }
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                return true
            }
            mainHandler.post {
                try {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("الموقع في الخلفية أثناء الرحلة")
                        .setMessage("لكي يستمر تتبّع موقع الدراجة وتقدّم المسار عند إطفاء الشاشة أو تبديل التطبيق، اختر «السماح طوال الوقت» في إعدادات الموقع. لن يعمل التتبّع إلا أثناء رحلة نشطة.")
                        .setPositiveButton("متابعة") { _, _ ->
                            requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 1003)
                        }
                        .setNegativeButton("لاحقاً") { _, _ ->
                            webView.evaluateJavascript("window.__madarOnPermissionResult && window.__madarOnPermissionResult('background_location', false);", null)
                        }
                        .show()
                } catch (_: Exception) {
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 1003)
                }
            }
            return false
        }

        @JavascriptInterface
        fun isIgnoringBatteryOptimizations(): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    pm?.isIgnoringBatteryOptimizations(packageName) == true
                } else {
                    true
                }
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun openBatteryOptimizationSettings(): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    startActivity(intent)
                    true
                } else {
                    false
                }
            } catch (_: Exception) {
                try {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }
    }

    private val rideServiceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                RideTrackingService.BROADCAST_LOCATION -> {
                    val lat = intent.getDoubleExtra(RideTrackingService.EXTRA_LAT, Double.NaN)
                    val lng = intent.getDoubleExtra(RideTrackingService.EXTRA_LNG, Double.NaN)
                    val acc = intent.getFloatExtra(RideTrackingService.EXTRA_ACCURACY, -1f)
                    val dist = intent.getDoubleExtra(RideTrackingService.EXTRA_TOTAL_DIST_M, 0.0)
                    val elapsed = intent.getLongExtra(RideTrackingService.EXTRA_ELAPSED_SEC, 0L)
                    if (!lat.isNaN() && !lng.isNaN()) {
                        val payload = "{\"lat\":$lat,\"lng\":$lng,\"accuracyM\":$acc,\"totalDistanceM\":$dist,\"elapsedSec\":$elapsed}"
                        mainHandler.post {
                            webView.evaluateJavascript("window.__madarOnBackgroundLocation && window.__madarOnBackgroundLocation($payload);", null)
                        }
                    }
                }
                RideTrackingService.BROADCAST_STOP_REQUEST -> {
                    mainHandler.post {
                        webView.evaluateJavascript("window.__madarOnBackgroundStopRequest && window.__madarOnBackgroundStopRequest();", null)
                    }
                }
            }
        }
    }
    private var rideReceiverRegistered: Boolean = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // v8.6.25-beta: App Check (Play Integrity) attests smart-assistant calls.
        // Installed first in onCreate, before any Firebase AI Logic call.
        try {
            FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                PlayIntegrityAppCheckProviderFactory.getInstance()
            )
            FirebaseAppCheck.getInstance().setTokenAutoRefreshEnabled(true)
        } catch (_: Exception) {}
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        firebaseAnalytics = FirebaseAnalytics.getInstance(this)
        val openBundle = Bundle().apply {
            putString("app_version", try { packageManager.getPackageInfo(packageName, 0).versionName ?: "5.6" } catch (_: Exception) { "5.6" })
        }
        firebaseAnalytics.logEvent("madar_app_open", openBundle)
        try {
            val cl = FirebaseCrashlytics.getInstance()
            cl.setCrashlyticsCollectionEnabled(true)
            cl.setCustomKey("app_version", try { packageManager.getPackageInfo(packageName, 0).versionName ?: "7.0" } catch (_: Exception) { "7.0" })
        } catch (_: Exception) {}
        if (firebaseAuth.currentUser == null) {
            firebaseAuth.signInAnonymously()
        }

        webView = WebView(this)
        webView.setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            setGeolocationEnabled(true)
            allowFileAccess = false
            allowContentAccess = false
            databaseEnabled = true
            // v8.6.89-beta: identify the app; public OpenStreetMap servers refuse anonymous clients
            userAgentString = "$userAgentString MadarCycling/8.6.92"
            mediaPlaybackRequiresUserGesture = false
            cacheMode = android.webkit.WebSettings.LOAD_CACHE_ELSE_NETWORK
        }

        initNativeTts()
        webView.addJavascriptInterface(AndroidBleBridge(), "AndroidBleBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return true
                if (url.startsWith("file:///android_asset/") || url == "about:blank") {
                    return false
                }
                if (url.startsWith("https://") || url.startsWith("http://")) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (_: Exception) {}
                }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                val fineGranted = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED

                if (fineGranted) {
                    callback?.invoke(origin, true, false)
                } else {
                    pendingGeoOrigin = origin
                    pendingGeoCallback = callback
                    locationPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }
            }
        }

        handleAdminFeedbackIntent(intent)
        try {
            val filter = IntentFilter().apply {
                addAction(RideTrackingService.BROADCAST_LOCATION)
                addAction(RideTrackingService.BROADCAST_STOP_REQUEST)
            }
            ContextCompat.registerReceiver(this, rideServiceReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            rideReceiverRegistered = true
        } catch (_: Exception) {}
        webView.loadUrl("file:///android_asset/index.html")
        // v8.6.83-beta: Do NOT request POST_NOTIFICATIONS unconditionally on launch.
        // Permission is requested on-demand with a clear Arabic rationale via AndroidBleBridge.requestNotificationPermissionWithRationale().
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAdminFeedbackIntent(intent)
        if (isVerifiedOwner && pendingOpenAdminFeedback) {
            val rid = pendingHighlightRideId
            pendingOpenAdminFeedback = false
            pendingHighlightRideId = ""
            mainHandler.post {
                webView.evaluateJavascript("window.openAdminFeedbackSection && window.openAdminFeedbackSection(" + JSONObject.quote(rid) + ");", null)
            }
        }
    }

    private fun handleAdminFeedbackIntent(intent: Intent?) {
        if (intent?.getBooleanExtra("open_admin_feedback", false) == true) {
            pendingOpenAdminFeedback = true
            pendingHighlightRideId = intent.getStringExtra("highlight_ride_id") ?: ""
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            1002 -> mainHandler.post {
                webView.evaluateJavascript("window.__madarOnPermissionResult && window.__madarOnPermissionResult('notification', $granted);", null)
            }
            1003 -> mainHandler.post {
                webView.evaluateJavascript("window.__madarOnPermissionResult && window.__madarOnPermissionResult('background_location', $granted);", null)
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1002)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun getInstalledVersionCode(): Long {
        return try {
            val info = packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
        } catch (_: Exception) {
            0L
        }
    }

    private fun getInstalledVersionName(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "5.0"
        } catch (_: Exception) {
            "5.0"
        }
    }

    private fun isNewerRelease(tagName: String): Boolean {
        // v8.6.42-beta: strip "-beta"/"-buildNN" suffixes on BOTH sides before
        // comparing. Previously local "8.6.41-beta" parsed as [8,6,0], so the
        // older official 8.6.40 looked newer and beta nagged every launch.
        val cleanRemote = tagName.removePrefix("v").substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
        val cleanLocal = getInstalledVersionName().substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(cleanRemote.size, cleanLocal.size)
        for (i in 0 until maxLen) {
            val r = cleanRemote.getOrElse(i) { 0 }
            val l = cleanLocal.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }

    private fun checkForGitHubUpdate(manual: Boolean) {
        // v8.6.42-beta: the beta app (com.cyclingloop.app.beta) never shows the
        // official-release update banner/notification; official app unchanged.
        if (packageName.endsWith(".beta")) {
            if (manual) postJs("window.onAppUpdateChecked(false, '', '', 'هذي نسخة تجريبية — تنبيه التحديث الرسمي ما يظهر فيها')")
            return
        }
        Thread {
            try {
                val conn = (URL(githubReleaseApi).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "MadarCyclingApp")
                    connectTimeout = 7000
                    readTimeout = 7000
                }
                if (conn.responseCode != 200) {
                    if (manual) postJs("window.onAppUpdateChecked(false, '', '', 'تعذر الاتصال بخادم التحديثات')")
                    return@Thread
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val tag = json.optString("tag_name", "")
                val assets = json.optJSONArray("assets")
                var apkUrl = ""
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val name = asset.optString("name", "")
                        if (name.endsWith(".apk")) {
                            apkUrl = asset.optString("browser_download_url", "")
                            break
                        }
                    }
                }
                val cleanVer = tag.removePrefix("v").substringBefore("-")
                if (tag.isNotEmpty() && apkUrl.isNotEmpty() && isNewerRelease(tag)) {
                    showUpdateNotification(cleanVer)
                    val safeVer = cleanVer.replace("'", "")
                    val safeUrl = apkUrl.replace("'", "")
                    postJs("window.onAppUpdateChecked(true, '$safeVer', '$safeUrl', '')")
                } else {
                    if (manual) postJs("window.onAppUpdateChecked(false, '', '', 'التطبيق محدّث على آخر إصدار')")
                }
            } catch (_: Exception) {
                if (manual) postJs("window.onAppUpdateChecked(false, '', '', 'تحقق من اتصال الإنترنت')")
            }
        }.start()
    }

    private fun showUpdateNotification(newVersion: String) {
        try {
            val channelId = "madar_updates"
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(channelId, "تحديثات تطبيق مدار", NotificationManager.IMPORTANCE_HIGH)
                nm.createNotificationChannel(ch)
            }
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, channelId)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("تحديث جديد متاح لتطبيق مدار")
                .setContentText("الإصدار $newVersion جاهز للتثبيت من داخل التطبيق")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(4001, notif)
        } catch (_: Exception) {}
    }

    private fun downloadApkAndInstall(apkUrl: String) {
        if (!isAllowedUpdateApkUrl(apkUrl)) {
            postJs("window.onUpdateProgress(-1, 'رابط التحديث مرفوض: يجب أن يكون من مستودع مدار الرسمي على GitHub')")
            return
        }
        Thread {
            try {
                postJs("window.onUpdateProgress(5, 'جاري تحميل التحديث...')")
                val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                }
                conn.connect()
                if (conn.responseCode != 200) {
                    postJs("window.onUpdateProgress(-1, 'فشل تحميل ملف التحديث')")
                    return@Thread
                }
                val total = conn.contentLength.toLong()
                val outFile = File(cacheDir, "madar_update.apk")
                if (outFile.exists()) outFile.delete()
                conn.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buf = ByteArray(8192)
                        var downloaded = 0L
                        var lastPct = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            if (total > 0) {
                                val pct = ((downloaded * 100) / total).toInt().coerceIn(5, 99)
                                if (pct >= lastPct + 5) {
                                    lastPct = pct
                                    postJs("window.onUpdateProgress($pct, 'جاري التحميل $pct%...')")
                                }
                            }
                        }
                    }
                }
                postJs("window.onUpdateProgress(100, 'جاري فتح المثبت...')")
                mainHandler.post { installApk(outFile) }
            } catch (_: Exception) {
                postJs("window.onUpdateProgress(-1, 'تعذر إكمال التحميل')")
            }
        }.start()
    }

    private fun installApk(apkFile: File) {
        try {
            val currentCerts = getPackageCertSha256(null)
            val apkCerts = getPackageCertSha256(apkFile.absolutePath)
            // Key rotation: 8.6.44 itself is signed with the new key above, so
            // updates signed with that same key match the installed certificate
            // and install normally via the intersection check below. This
            // transition branch is retained for any future update signed with
            // a known different key, which cannot install over this copy
            // (Android refuses a different signature): it would show the
            // transition steps instead of a verification-failure message.
            // Any other mismatch (unknown signature) stays rejected.
            val newCert = madarNewSigningCertSha256.lowercase().replace(":", "").trim()
            if (newCert.isNotEmpty() && apkCerts.contains(newCert) && !currentCerts.contains(newCert)) {
                try { apkFile.delete() } catch (_: Exception) {}
                postJs("window.onKeyTransitionUpdate && window.onKeyTransitionUpdate()")
                return
            }
            if (currentCerts.isEmpty() || apkCerts.isEmpty() || currentCerts.intersect(apkCerts).isEmpty()) {
                try { apkFile.delete() } catch (_: Exception) {}
                postJs("window.onUpdateProgress(-1, 'فشل التحقق من توقيع ملف التحديث أو اسم الحزمة — أُلغي التثبيت')")
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                postJs("window.onUpdateProgress(-1, 'فعّل خيار السماح بتثبيت التطبيقات ثم اضغط تحديث مجدداً')")
                val permIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                startActivity(permIntent)
                return
            }
            val apkUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(installIntent)
        } catch (_: Exception) {
            postJs("window.onUpdateProgress(-1, 'تعذر فتح مثبت التحديث')")
        }
    }

    private fun postJs(js: String) {
        mainHandler.post {
            webView.evaluateJavascript(js, null)
        }
    }

    private fun checkBlePermissionsAndScan() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        if (needed.isNotEmpty()) {
            blePermissionLauncher.launch(needed.toTypedArray())
        } else {
            startBleHeartRateScan()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleHeartRateScan() {
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter
        if (adapter == null || !adapter.isEnabled) {
            notifyWatchStatus("يرجى تشغيل البلوتوث في الهاتف أولاً", true)
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            notifyWatchStatus("البلوتوث غير متاح", true)
            return
        }
        if (isScanning) return
        isScanning = true

        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(hrServiceUuid)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                val device = result?.device ?: return
                if (!isScanning) return
                isScanning = false
                scanner.stopScan(this)
                val name = device.name ?: "Huawei Watch"
                notifyWatchStatus("تم العثور على $name، جاري الاتصال...", false)
                connectToHeartRateDevice(device, name)
            }
        }

        scanner.startScan(listOf(filter), settings, callback)
        mainHandler.postDelayed({
            if (isScanning) {
                isScanning = false
                try { scanner.stopScan(callback) } catch (_: Exception) {}
                notifyWatchStatus("لم يتم العثور على ساعة تبث نبض القلب؛ فعّل (بث معدل ضربات القلب) في ساعة هواوي", true)
            }
        }, 10000)
    }

    @SuppressLint("MissingPermission")
    private fun connectToHeartRateDevice(device: BluetoothDevice, deviceName: String) {
        bluetoothGatt?.close()
        bluetoothGatt = device.connectGatt(this, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    notifyWatchStatus("تم ربط الساعة بنجاح!", false)
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    notifyWatchStatus("انقطع الاتصال بالساعة", true)
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val service = gatt.getService(hrServiceUuid) ?: return
                val char = service.getCharacteristic(hrCharUuid) ?: return
                gatt.setCharacteristicNotification(char, true)
                val desc = char.getDescriptor(cccDescUuid)
                if (desc != null) {
                    desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    gatt.writeDescriptor(desc)
                }
            }

            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (characteristic.uuid == hrCharUuid) {
                    val data = characteristic.value ?: return
                    if (data.isEmpty()) return
                    val flag = data[0].toInt()
                    val isUint16 = (flag and 0x01) != 0
                    val bpm = if (isUint16 && data.size >= 3) {
                        ((data[2].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                    } else if (data.size >= 2) {
                        data[1].toInt() and 0xFF
                    } else 0
                    if (bpm > 0) {
                        mainHandler.post {
                            webView.evaluateJavascript("window.onHeartRateData($bpm, '${deviceName.replace("'", "")}')", null)
                        }
                    }
                }
            }
        })
    }

    private fun notifyWatchStatus(msg: String, isError: Boolean) {
        val safeMsg = msg.replace("'", "")
        mainHandler.post {
            webView.evaluateJavascript("window.onWatchStatus('$safeMsg', $isError)", null)
        }
    }

    override fun onPause() {
        isAppForeground = false
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        isAppForeground = true
        if (RideTrackingService.isRunning) {
            val snap = RideTrackingService.snapshotJson()
            mainHandler.post {
                webView.evaluateJavascript("window.__madarOnBackgroundResume && window.__madarOnBackgroundResume($snap);", null)
            }
        }
        val now = System.currentTimeMillis()
        if (now - lastUpdateCheckMs > 10000L) {
            lastUpdateCheckMs = now
            mainHandler.postDelayed({ checkForGitHubUpdate(manual = false) }, 800L)
        }
    }

    override fun onDestroy() {
        ridersListener?.remove()
        friendsListener?.remove()
        invitesListener?.remove()
        releaseNativeVoicePlayer()
        try {
            nativeTts?.stop()
            nativeTts?.shutdown()
            nativeTts = null
        } catch (_: Exception) {}
        if (rideReceiverRegistered) {
            try { unregisterReceiver(rideServiceReceiver) } catch (_: Exception) {}
            rideReceiverRegistered = false
        }
        try { bluetoothGatt?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun stopOwnerFeedbackListener() {
        feedbackAdminListener?.remove()
        feedbackAdminListener = null
        initialFeedbackSnapshotDone = false
        knownFeedbackIds.clear()
        mainHandler.post {
            webView.evaluateJavascript("window.onOwnerFeedbackBadgeUpdate && window.onOwnerFeedbackBadgeUpdate(0);", null)
        }
    }

    private fun startOwnerFeedbackListener() {
        if (feedbackAdminListener != null) return
        initialFeedbackSnapshotDone = false
        knownFeedbackIds.clear()
        feedbackAdminListener = firestore.collectionGroup("rideFeedback")
            .addSnapshotListener { snap, err ->
                if (err != null || snap == null) return@addSnapshotListener
                var unreviewed = 0
                for (doc in snap.documents) {
                    if (doc.getBoolean("reviewed") != true) unreviewed++
                }
                mainHandler.post {
                    webView.evaluateJavascript("window.onOwnerFeedbackBadgeUpdate && window.onOwnerFeedbackBadgeUpdate($unreviewed);", null)
                }
                if (!initialFeedbackSnapshotDone) {
                    for (doc in snap.documents) knownFeedbackIds.add(doc.id)
                    initialFeedbackSnapshotDone = true
                    return@addSnapshotListener
                }
                val notifyEnabled = ownerPrefs.getBoolean("notify_new_feedback", true)
                val showSnippet = ownerPrefs.getBoolean("notify_show_snippet", true)
                for (dc in snap.documentChanges) {
                    if (dc.type == DocumentChange.Type.ADDED) {
                        val doc = dc.document
                        if (knownFeedbackIds.contains(doc.id)) continue
                        knownFeedbackIds.add(doc.id)
                        if (doc.getBoolean("reviewed") == true || !notifyEnabled) continue
                        val uname = doc.getString("username") ?: "user"
                        val rating = (doc.getLong("overallRating") ?: 5L).toInt()
                        val safety = (doc.getLong("safetyRating") ?: 0L).toInt()
                        val rawNote = (doc.getString("note") ?: "").trim()
                        val snippet = if (showSnippet && rawNote.isNotBlank()) rawNote.take(80) else ""
                        val obj = JSONObject().apply {
                            put("rideId", doc.id)
                            put("username", uname)
                            put("overallRating", rating)
                            put("safetyRating", safety)
                            put("noteSnippet", snippet)
                            put("docPath", doc.reference.path)
                        }
                        mainHandler.post {
                            webView.evaluateJavascript("window.onNewRideFeedbackAlert && window.onNewRideFeedbackAlert(" + JSONObject.quote(obj.toString()) + ");", null)
                        }
                        if (!isAppForeground) {
                            val title = if (safety in 1..2) "تنبيه أمان في مسار مدار ⚠️" else "تقييم رحلة جديد في مدار ⭐"
                            val bodyText = if (snippet.isNotBlank()) "@$uname قيّم رحلته $rating/5 • $snippet" else "@$uname قيّم رحلته $rating/5"
                            showOwnerFeedbackNotification(title, bodyText, doc.id)
                        }
                    }
                }
            }
    }

    private fun showOwnerFeedbackNotification(title: String, bodyText: String, rideId: String) {
        showMadarFeedbackNotification(this, title, bodyText, rideId)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}

fun showMadarFeedbackNotification(ctx: Context, title: String, bodyText: String, rideId: String) {
    try {
        val channelId = "madar_feedback_alerts"
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "تقييمات مدار", NotificationManager.IMPORTANCE_HIGH)
            nm.createNotificationChannel(ch)
        }
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_admin_feedback", true)
            putExtra("highlight_ride_id", rideId)
        }
        val pi = PendingIntent.getActivity(
            ctx,
            (System.currentTimeMillis() % 100000).toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(ctx, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(5000 + (rideId.hashCode() and 0x7fff), notif)
    } catch (_: Exception) {}
}

class RideTrackingService : Service(), LocationListener {

    companion object {
        const val CHANNEL_ID = "madar_active_ride_channel"
        const val NOTIFICATION_ID = 8683

        const val ACTION_START = "com.cyclingloop.app.action.RIDE_START"
        const val ACTION_UPDATE = "com.cyclingloop.app.action.RIDE_UPDATE"
        const val ACTION_STOP = "com.cyclingloop.app.action.RIDE_STOP"

        const val BROADCAST_LOCATION = "com.cyclingloop.app.broadcast.RIDE_LOCATION"
        const val BROADCAST_STOP_REQUEST = "com.cyclingloop.app.broadcast.RIDE_STOP_REQUEST"

        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_SUBTITLE = "extra_subtitle"
        const val EXTRA_DISTANCE_KM = "extra_distance_km"
        const val EXTRA_DURATION_TEXT = "extra_duration_text"
        const val EXTRA_LAT = "extra_lat"
        const val EXTRA_LNG = "extra_lng"
        const val EXTRA_ACCURACY = "extra_accuracy"
        const val EXTRA_TOTAL_DIST_M = "extra_total_dist_m"
        const val EXTRA_ELAPSED_SEC = "extra_elapsed_sec"
        const val EXTRA_TIMESTAMP_MS = "extra_timestamp_ms"

        @Volatile var isRunning: Boolean = false
        @Volatile var startedAtMs: Long = 0L
        @Volatile var lastLat: Double = Double.NaN
        @Volatile var lastLng: Double = Double.NaN
        @Volatile var lastAccuracyM: Float = -1f
        @Volatile var totalDistanceM: Double = 0.0
        @Volatile var lastTimestampMs: Long = 0L
        @Volatile var lastTitle: String = "مدار — رحلة جارية"
        @Volatile var lastSubtitle: String = "جارٍ تتبّع الموقع في الخلفية"

        fun snapshotJson(): String {
            val elapsedSec = if (isRunning && startedAtMs > 0L) {
                ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L)
            } else {
                0L
            }
            val latStr = if (!lastLat.isNaN()) lastLat.toString() else "null"
            val lngStr = if (!lastLng.isNaN()) lastLng.toString() else "null"
            return "{" +
                "\"running\":$isRunning," +
                "\"startedAtMs\":$startedAtMs," +
                "\"elapsedSec\":$elapsedSec," +
                "\"lat\":$latStr," +
                "\"lng\":$lngStr," +
                "\"accuracyM\":$lastAccuracyM," +
                "\"totalDistanceM\":${"%.1f".format(totalDistanceM)}," +
                "\"timestampMs\":$lastTimestampMs" +
                "}"
        }
    }

    private var locationManager: LocationManager? = null
    private var prevLocation: Location? = null
    private var lastGpsNanos: Long = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // User tapped "إيقاف الرحلة" in the persistent notification or app finished ride.
                sendBroadcast(Intent(BROADCAST_STOP_REQUEST).setPackage(packageName))
                stopTrackingAndSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                val distKm = intent.getStringExtra(EXTRA_DISTANCE_KM)
                val durTxt = intent.getStringExtra(EXTRA_DURATION_TEXT)
                val subtitle = when {
                    !distKm.isNullOrBlank() && !durTxt.isNullOrBlank() -> "المسافة: $distKm كم • المدة: $durTxt"
                    !intent.getStringExtra(EXTRA_SUBTITLE).isNullOrBlank() -> intent.getStringExtra(EXTRA_SUBTITLE)!!
                    else -> lastSubtitle
                }
                lastSubtitle = subtitle
                if (isRunning) {
                    updateNotification(lastTitle, lastSubtitle)
                }
                return START_STICKY
            }
            ACTION_START, null -> {
                val title = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "مدار — رحلة جارية"
                val subtitle = intent?.getStringExtra(EXTRA_SUBTITLE)?.takeIf { it.isNotBlank() } ?: "التتبّع والتوجيه يعملان في الخلفية"
                lastTitle = title
                lastSubtitle = subtitle
                if (!isRunning) {
                    startedAtMs = System.currentTimeMillis()
                    totalDistanceM = 0.0
                    prevLocation = null
                    lastGpsNanos = 0L
                    lastLat = Double.NaN
                    lastLng = Double.NaN
                    lastAccuracyM = -1f
                }
                isRunning = true
                val notif = buildNotification(lastTitle, lastSubtitle)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notif)
                }
                acquireWakeLock()
                startLocationUpdates()
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Madar::ActiveRideWakeLock")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld == false) {
                // Bounded timeout (6 hours max) so it can never leak forever.
                wakeLock?.acquire(6L * 60L * 60L * 1000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun startLocationUpdates() {
        val lm = locationManager ?: return
        if (!hasLocationPermission()) return
        try {
            lm.removeUpdates(this)
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 3f, this)
            }
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 10f, this)
            }
        } catch (_: SecurityException) {
            // Permission revoked while running — keep service safe without crashing.
        } catch (_: Exception) {}
    }

    override fun onLocationChanged(location: Location) {
        if (!isRunning) return
        val acc = location.accuracy
        if (acc > 100f) return // Ignore coarse inaccurate spikes
        // v8.6.92-beta: measure between fixes of one kind only. Network fixes are used for distance
        // only when GPS has been silent for 15s, otherwise GPS/network zig-zag doubles the total.
        val isGps = location.provider == LocationManager.GPS_PROVIDER
        val now = location.elapsedRealtimeNanos
        if (isGps) lastGpsNanos = now
        val gpsAlive = lastGpsNanos > 0L && now - lastGpsNanos < 15_000_000_000L
        if (acc <= 35f && (isGps || !gpsAlive)) {
            val prev = prevLocation
            if (prev == null || prev.provider != location.provider) {
                prevLocation = location
            } else {
                val d = prev.distanceTo(location).toDouble()
                val dt = (now - prev.elapsedRealtimeNanos) / 1_000_000_000.0
                if (d >= 4.0 && dt > 0) {
                    // faster than 65 km/h is a jump, not cycling
                    if (d / dt <= 18.0) totalDistanceM += d
                    prevLocation = location
                }
            }
        }
        lastLat = location.latitude
        lastLng = location.longitude
        lastAccuracyM = acc
        lastTimestampMs = location.time

        val elapsedSec = if (startedAtMs > 0L) ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L) else 0L
        val intent = Intent(BROADCAST_LOCATION).apply {
            setPackage(packageName)
            putExtra(EXTRA_LAT, lastLat)
            putExtra(EXTRA_LNG, lastLng)
            putExtra(EXTRA_ACCURACY, acc)
            putExtra(EXTRA_TOTAL_DIST_M, totalDistanceM)
            putExtra(EXTRA_ELAPSED_SEC, elapsedSec)
            putExtra(EXTRA_TIMESTAMP_MS, lastTimestampMs)
        }
        sendBroadcast(intent)
    }

    @Deprecated("Required for older Android APIs")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun stopTrackingAndSelf() {
        isRunning = false
        try {
            locationManager?.removeUpdates(this)
        } catch (_: Exception) {}
        releaseWakeLock()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        try { locationManager?.removeUpdates(this) } catch (_: Exception) {}
        releaseWakeLock()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val ch = NotificationChannel(
                CHANNEL_ID,
                "الرحلة الجارية (الخلفية)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار دائم يوضّح أن رحلة مدار جارية ويستمر تتبّع الموقع في الخلفية."
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(title: String, subtitle: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val openPending = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val stopIntent = Intent(this, RideTrackingService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(this, 1, stopIntent, piFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "إيقاف الرحلة", stopPending)
            .build()
    }

    private fun updateNotification(title: String, subtitle: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(title, subtitle))
    }
}
