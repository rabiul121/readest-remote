package com.example.readestremote

import android.app.NotificationManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.wifi.WifiManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.Manifest
import android.content.pm.PackageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.InputType
import android.text.InputFilter
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import androidx.activity.ComponentActivity
import java.net.HttpURLConnection
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class MainActivity : ComponentActivity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("remote_settings", MODE_PRIVATE) }

    private lateinit var passcodeInput: EditText
    private var remoteWebView: WebView? = null
    private lateinit var status: TextView
    private lateinit var statusDot: View
    private lateinit var connectButton: Button
    private var discoveredReceivers = emptyList<DiscoveredReceiver>()
    private var selectedReceiverHost: String? = null
    private var discoveryStatus = "Searching starts automatically on this screen."
    private var discoveryInProgress = false
    private var busy = false
    private var themeMode = THEME_AUTO
    private var readingMode = MODE_NORMAL
    private var receiverMode = MODE_NORMAL
    private var modeRequestPending = false
    private var showSettings = false
    private var speedSettingsExpanded = false
    private var speedAudioEnabled = false
    private var speedAudioRate = 1.0f

    private data class Palette(
        val background: Int,
        val surface: Int,
        val raised: Int,
        val foreground: Int,
        val muted: Int,
        val outline: Int,
        val accent: Int,
        val accentText: Int,
        val success: Int,
        val danger: Int,
    )

    private val palette: Palette
        get() {
            val systemDark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
            val dark = themeMode == THEME_DARK || (themeMode == THEME_AUTO && systemDark)
            return if (dark) Palette(
                background = Color.rgb(13, 19, 32),
                surface = Color.rgb(24, 33, 49),
                raised = Color.rgb(37, 49, 68),
                foreground = Color.rgb(239, 244, 252),
                muted = Color.rgb(166, 180, 200),
                outline = Color.rgb(66, 82, 106),
                accent = Color.rgb(83, 143, 255),
                accentText = Color.WHITE,
                success = Color.rgb(89, 204, 150),
                danger = Color.rgb(255, 126, 126),
            ) else Palette(
                background = Color.rgb(243, 247, 252),
                surface = Color.WHITE,
                raised = Color.rgb(230, 238, 249),
                foreground = Color.rgb(24, 37, 57),
                muted = Color.rgb(91, 107, 128),
                outline = Color.rgb(202, 214, 230),
                accent = Color.rgb(38, 100, 206),
                accentText = Color.WHITE,
                success = Color.rgb(22, 137, 88),
                danger = Color.rgb(190, 54, 54),
            )
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        themeMode = prefs.getString(KEY_THEME_MODE, THEME_AUTO) ?: THEME_AUTO
        // Start with Normal selected in the remote UI. Keep the last successful
        // receiver mode separately so the next command can deactivate it.
        readingMode = MODE_NORMAL
        receiverMode = prefs.getString(KEY_READING_MODE, MODE_NORMAL) ?: MODE_NORMAL
        showSettings = !hasSavedPairing()
        syncPinnedNotification()
        renderUi()
        if (showSettings) discoverReceivers()
    }

    private fun renderUi() {
        val passcodeDraft = if (::passcodeInput.isInitialized) passcodeInput.text.toString() else ""
        val colors = palette
        window.statusBarColor = colors.background
        window.navigationBarColor = colors.background
        @Suppress("DEPRECATION")
        run {
            window.decorView.systemUiVisibility = if (isLight(colors.background)) {
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            } else 0
        }

        if (!showSettings) {
            renderRemoteUi(colors)
            return
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(22))
            setBackgroundColor(colors.background)
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            if (showSettings) addView(content)
        }
        val insetTarget: View = if (showSettings) scroll else content
        insetTarget.setOnApplyWindowInsetsListener { _, insets ->
                val topInset: Int
                val bottomInset: Int
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars())
                    topInset = bars.top
                    bottomInset = bars.bottom
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        topInset = insets.systemWindowInsetTop
                        bottomInset = insets.systemWindowInsetBottom
                    }
                }
                content.setPadding(dp(20), dp(18) + topInset, dp(20), dp(22) + bottomInset)
                insets
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleBlock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleBlock.addView(TextView(this).apply {
            text = if (showSettings) "Connection settings" else "Readest Remote"
            textSize = 25f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(colors.foreground)
        }, matchWrap())
        titleBlock.addView(TextView(this).apply {
            text = if (showSettings) "Find your laptop and connect with its 4-8 digit passcode" else "A simple remote for your reading session"
            textSize = 13f
            setTextColor(colors.muted)
            setPadding(0, dp(3), 0, 0)
        }, matchWrap())
        topRow.addView(titleBlock, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (readingMode != MODE_SPEED) {
            topRow.addView(iconButton(themeIcon(), themeDescription(), colors) {
                themeMode = when (themeMode) {
                    THEME_AUTO -> THEME_LIGHT
                    THEME_LIGHT -> THEME_DARK
                    else -> THEME_AUTO
                }
                prefs.edit().putString(KEY_THEME_MODE, themeMode).apply()
                renderUi()
            }, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginStart = dp(4) })
        }
        if (!showSettings && readingMode != MODE_SPEED) {
            topRow.addView(iconButton(
                if (prefs.getBoolean(KEY_NOTIFICATION_PINNED, false)) R.drawable.ic_pin_filled else R.drawable.ic_pin,
                if (prefs.getBoolean(KEY_NOTIFICATION_PINNED, false)) "Unpin reading controls notification" else "Pin reading controls notification",
                colors,
            ) { togglePinnedNotification() }, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginStart = dp(4) })
        }
        if (showSettings && hasSavedPairing()) {
            topRow.addView(iconButton(R.drawable.ic_back, "Back to remote controls", colors) {
                showSettings = false
                renderUi()
            }, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginStart = dp(4) })
        } else if (!showSettings) {
            topRow.addView(iconButton(R.drawable.ic_settings, "Connection settings", colors) {
                showSettings = true
                renderUi()
                discoverReceivers()
            }, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginStart = dp(4) })
        }
        content.addView(topRow, matchWrap())

        if (!showSettings) {
            content.addView(sectionLabel("READING MODE", colors), topMargin(14))
            val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            modeRow.addView(readingModeButton("Normal", MODE_NORMAL, R.drawable.ic_reading_mode, colors), weightButton())
            modeRow.addView(readingModeButton("Auto", MODE_AUTOSCROLL, R.drawable.ic_mode_autoscroll, colors), weightButton().apply { marginStart = dp(5) })
            modeRow.addView(readingModeButton("Paragraph", MODE_PARAGRAPH, R.drawable.ic_mode_paragraph, colors), weightButton().apply { marginStart = dp(5) })
            modeRow.addView(readingModeButton("Speed", MODE_SPEED, R.drawable.ic_mode_speed, colors), weightButton().apply { marginStart = dp(5) })
            modeRow.addView(readingModeButton("TTS", MODE_TTS, R.drawable.ic_mode_tts, colors), weightButton().apply { marginStart = dp(5) })
            content.addView(modeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)).apply { topMargin = dp(5) })
        }

        if (!showSettings && readingMode == MODE_SPEED) {
            val wordControls = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            wordControls.addView(actionButton("Previous", "Previous word", colors) {
                sendAction("rsvp_previous_word")
            }, LinearLayout.LayoutParams(0, dp(64), 1f).apply { marginEnd = dp(6) })
            wordControls.addView(actionButton("Ⅱ / ▶", "Play or pause speed reading", colors) {
                sendAction("speed_pause")
            }, LinearLayout.LayoutParams(0, dp(64), 1.4f).apply {
                marginStart = dp(6)
                marginEnd = dp(6)
            })
            wordControls.addView(actionButton("Next", "Next word", colors) {
                sendAction("rsvp_next_word")
            }, LinearLayout.LayoutParams(0, dp(64), 1f).apply { marginStart = dp(6) })
            content.addView(wordControls, topMargin(22))

            val audioControls = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                val audioButton = iconButton(
                    if (speedAudioEnabled) R.drawable.ic_audio_on else R.drawable.ic_audio_off,
                    if (speedAudioEnabled) "Stop Readest audio" else "Play Readest audio from the current word",
                    colors,
                ) {
                    sendAction("rsvp_audio_toggle") { succeeded ->
                        if (succeeded) {
                            speedAudioEnabled = !speedAudioEnabled
                            renderUi()
                        }
                    }
                }
                addView(audioButton, LinearLayout.LayoutParams(dp(54), dp(54)).apply { marginEnd = dp(10) })
                if (speedAudioEnabled) {
                    lateinit var rateButton: Button
                    rateButton = actionButton("Audio speed  ${"%.2f".format(java.util.Locale.US, speedAudioRate)}x", "Select audio speed from 0.50x to 3.00x", colors) {
                        val rates = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.25f, 2.5f, 2.75f, 3f)
                        PopupMenu(this@MainActivity, rateButton).apply {
                            rates.forEachIndexed { index, rate ->
                                menu.add(0, index, index, "${"%.2f".format(java.util.Locale.US, rate)}x")
                            }
                            setOnMenuItemClickListener { item ->
                                val selectedRate = rates[item.itemId]
                                sendAction(
                                    "rsvp_audio_rate",
                                    extraData = JSONObject().put("rate", selectedRate.toDouble()),
                                ) { succeeded ->
                                    if (succeeded) {
                                        speedAudioRate = selectedRate
                                        renderUi()
                                    }
                                }
                                true
                            }
                            show()
                        }
                    }
                    addView(rateButton, LinearLayout.LayoutParams(0, dp(54), 1f))
                } else {
                    addView(actionButton("Slower", "Decrease speed with Left or Down", colors) {
                        sendAction("speed_slower")
                    }, LinearLayout.LayoutParams(0, dp(54), 1f))
                    addView(actionButton("Faster", "Increase speed with Right or Up", colors) {
                        sendAction("speed_faster")
                    }, LinearLayout.LayoutParams(0, dp(54), 1f).apply { marginStart = dp(8) })
                }
            }
            content.addView(audioControls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54)).apply {
                topMargin = dp(10)
            })

            val jumpControls = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                addView(actionButton("−15 words", "Jump back 15 words", colors) {
                    sendAction("rsvp_back_15")
                }, weightButton())
                addView(actionButton("+15 words", "Jump forward 15 words", colors) {
                    sendAction("rsvp_forward_15")
                }, weightButton().apply { marginStart = dp(8) })
            }
            content.addView(jumpControls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54)).apply {
                topMargin = dp(8)
            })

            val settingsToggle = iconButton(R.drawable.ic_settings, "Speed reading settings", colors) {
                speedSettingsExpanded = !speedSettingsExpanded
                renderUi()
            }
            content.addView(settingsToggle, LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(14)
            })
            if (speedSettingsExpanded) {
                val fontControls = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    addView(actionButton("A−", "Decrease Readest font size", colors) {
                        sendAction("font_smaller")
                    }, weightButton())
                    addView(actionButton("A+", "Increase Readest font size", colors) {
                        sendAction("font_larger")
                    }, weightButton().apply { marginStart = dp(8) })
                }
                content.addView(fontControls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54)).apply {
                    topMargin = dp(6)
                })
            }
            addStatusLine(content, colors, "Keep Readest focused on the laptop.")
            setContentView(content)
            return
        }

        if (!showSettings) {
            content.addView(sectionLabel(when (readingMode) {
                MODE_AUTOSCROLL -> "AUTO SCROLL"
                MODE_PARAGRAPH -> "PARAGRAPH READING"
                MODE_SPEED -> "SPEED READING · WPM"
                MODE_TTS -> "TEXT TO SPEECH"
                else -> "TURN PAGES"
            }, colors), topMargin(18))
            if (readingMode == MODE_AUTOSCROLL) {
                val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
                controls.addView(actionButton("−", "Slower auto scroll", colors) { sendAction("autoscroll_slower") }, weightButton())
                controls.addView(actionButton("Ⅱ / ▶", "Pause or resume auto scroll", colors) { sendAction("autoscroll_pause") }, weightButton().apply { marginStart = dp(8); marginEnd = dp(8) })
                controls.addView(actionButton("+", "Faster auto scroll", colors) { sendAction("autoscroll_faster") }, weightButton())
                content.addView(controls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)).apply { topMargin = dp(6) })
            } else if (readingMode == MODE_SPEED) {
                val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
                controls.addView(actionButton("− WPM", "Decrease speed reading pace", colors) { sendAction("speed_slower") }, weightButton())
                controls.addView(actionButton("Ⅱ / ▶", "Pause or resume speed reading", colors) { sendAction("speed_pause") }, weightButton().apply { marginStart = dp(8); marginEnd = dp(8) })
                controls.addView(actionButton("+ WPM", "Increase speed reading pace", colors) { sendAction("speed_faster") }, weightButton())
                content.addView(controls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)).apply { topMargin = dp(6) })
            }
            if (readingMode == MODE_TTS) {
                val ttsControls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
                ttsControls.addView(actionButton("◀", "Previous TTS sentence", colors) { sendAction("tts_previous") }, weightButton())
                ttsControls.addView(actionButton("Ⅱ / ▶", "Play or pause Text to Speech", colors) { sendAction("tts_pause") }, weightButton().apply { marginStart = dp(6); marginEnd = dp(6) })
                ttsControls.addView(actionButton("▶", "Next TTS sentence", colors) { sendAction("tts_next") }, weightButton())
                ttsControls.addView(actionButton("×", "Stop Text to Speech", colors) { selectReadingMode(MODE_NORMAL) }, weightButton().apply { marginStart = dp(6) })
                content.addView(ttsControls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)).apply { topMargin = dp(6) })
            }
            val pageRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val isSpeed = readingMode == MODE_SPEED
            pageRow.addView(pageButton("Previous page", R.drawable.ic_page_previous, if (isSpeed) "rsvp_previous" else "previous", colors, tall = true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(8) })
            pageRow.addView(pageButton("Next page", R.drawable.ic_page_next, if (isSpeed) "rsvp_next" else "next", colors, tall = true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = dp(8) })
            if (readingMode != MODE_TTS) content.addView(pageRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(6); bottomMargin = dp(8)
            })

            if (readingMode != MODE_TTS) content.addView(sectionLabel("CHAPTERS", colors), topMargin(if (readingMode == MODE_NORMAL || readingMode == MODE_PARAGRAPH) 22 else 10))
            val chapterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            chapterRow.addView(pageButton("Previous chapter", R.drawable.ic_chapter_previous, if (isSpeed) "rsvp_previous_chapter" else "previous_chapter", colors, tall = false),
                LinearLayout.LayoutParams(0, dp(76), 1f).apply { marginEnd = dp(8) })
            chapterRow.addView(pageButton("Next chapter", R.drawable.ic_chapter_next, if (isSpeed) "rsvp_next_chapter" else "next_chapter", colors, tall = false),
                LinearLayout.LayoutParams(0, dp(76), 1f).apply { marginStart = dp(8) })
            if (readingMode != MODE_TTS) content.addView(chapterRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(76)).apply {
                topMargin = dp(8)
            })

            val laptopTheme = Button(this).apply {
                text = "Cycle Readest\ntheme"
                contentDescription = "Cycle Readest between Auto, Day, and Night theme modes"
                isAllCaps = false
                setSingleLine(false)
                minLines = 2
                maxLines = 2
                gravity = Gravity.CENTER
                textSize = 12f
                setTextColor(colors.foreground)
                backgroundTintList = ColorStateList.valueOf(colors.surface)
                setOnClickListener {
                    vibrate(this)
                    sendAction("theme")
                }
            }
            val fontDown = actionButton("A−", "Decrease Readest font size", colors) {
                sendAction("font_smaller")
            }.apply { textSize = 18f }
            val fontUp = actionButton("A+", "Increase Readest font size", colors) {
                sendAction("font_larger")
            }.apply { textSize = 18f }
            val fontReset = actionButton("A0", "Reset Readest zoom to 100%", colors) {
                sendAction("font_reset")
            }.apply { textSize = 18f }
            val fullscreen = iconButton(R.drawable.ic_fullscreen, "Toggle Readest full screen", colors) {
                sendAction("fullscreen")
            }
            val bottomActions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                addView(fontDown, LinearLayout.LayoutParams(dp(54), dp(56)).apply { marginEnd = dp(6) })
                addView(fontUp, LinearLayout.LayoutParams(dp(54), dp(56)).apply { marginEnd = dp(8) })
                addView(fontReset, LinearLayout.LayoutParams(dp(54), dp(56)).apply { marginEnd = dp(8) })
                addView(fullscreen, LinearLayout.LayoutParams(dp(46), dp(56)).apply { marginEnd = dp(8) })
                addView(laptopTheme, LinearLayout.LayoutParams(0, dp(56), 1f))
            }
            addStatusLine(content, colors, "Keep Readest focused on the laptop.")
            content.addView(bottomActions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply {
                topMargin = dp(10)
            })
            val appActions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(actionButton("▶  Start Readest", "Start or focus Readest on the laptop", colors) {
                    sendAction("launch_readest")
                }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(6) })
                addView(actionButton("×  Close Readest", "Close Readest on the laptop", colors) {
                    sendAction("close_readest")
                }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(6) })
            }
            content.addView(appActions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                topMargin = dp(8)
            })
            content.addView(sectionLabel("READEST DIALOG KEYS", colors), topMargin(14))
            val dialogKeys = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                addView(actionButton("↑", "Move up in a Readest dialog", colors) {
                    sendAction("key_up")
                }, weightButton())
                addView(actionButton("↓", "Move down in a Readest dialog", colors) {
                    sendAction("key_down")
                }, weightButton().apply { marginStart = dp(6) })
                addView(actionButton("Enter", "Confirm the selected Readest dialog option", colors) {
                    sendAction("key_enter")
                }, weightButton().apply { marginStart = dp(6) })
                addView(actionButton("Esc", "Close or cancel a Readest dialog", colors) {
                    sendAction("key_escape")
                }, weightButton().apply { marginStart = dp(6) })
            }
            content.addView(dialogKeys, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                topMargin = dp(6)
            })
            setContentView(content)
            return
        }

        content.addView(sectionLabel("LAPTOP CONNECTION", colors), topMargin(22))
        val setupCard = card(colors)
        setupCard.addView(actionButton(
            if (discoveryInProgress) "Searching..." else "Search for laptop",
            "Search the current Wi-Fi network for your Readest Remote receiver",
            colors,
        ) { discoverReceivers() }, matchWrap())
        setupCard.addView(TextView(this).apply {
            text = discoveryStatus
            textSize = 13f
            setTextColor(colors.muted)
            setPadding(0, dp(8), 0, dp(4))
        }, matchWrap())
        discoveredReceivers.forEach { receiver ->
            val selected = receiver.host == selectedReceiverHost
            setupCard.addView(actionButton(
                "${if (selected) "✓ " else ""}Laptop (${receiver.host})",
                "Select the receiver at ${receiver.host}",
                colors,
            ) {
                selectedReceiverHost = receiver.host
                renderUi()
            }, topMargin(4))
        }
        passcodeInput = field("4-8 digit passcode set on the laptop", colors).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(8))
            transformationMethod = PasswordTransformationMethod.getInstance()
            setText(passcodeDraft)
            setSelection(text.length)
        }
        setupCard.addView(passcodeInput, topMargin(8))
        connectButton = actionButton("Connect", "Connect to the selected laptop using its 4-8 digit passcode", colors) {
            connectWithPasscode()
        }
        setupCard.addView(connectButton, topMargin(8))
        addStatusLine(setupCard, colors, "Set the same 4-8 digit passcode on the laptop. Keep both devices on the same Wi-Fi.")
        content.addView(setupCard, topMargin(8))

        setContentView(scroll)
    }

    private fun renderRemoteUi(colors: Palette) {
        val details = connectionDetails() ?: return
        disposeRemoteUi()
        val webView = WebView(this).apply {
            setBackgroundColor(colors.background)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            addJavascriptInterface(RemoteControlBridge(), "Native")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
            }
        }
        remoteWebView = webView
        setContentView(webView)
        executor.execute {
            var conn: HttpURLConnection? = null
            try {
                val (host, port, fingerprint, token, deviceId) = details
                conn = PinnedHttp.open(host, port, fingerprint, "/remote-ui", preferredWifiNetwork()).apply {
                    requestMethod = "GET"
                    connectTimeout = 4000
                    readTimeout = 5000
                    setRequestProperty("X-Device-Token", token)
                    setRequestProperty("X-Device-Id", deviceId)
                }
                val code = conn.responseCode
                if (code != 200) {
                    val detail = when (code) {
                        401 -> "Pairing was rejected. Open connection settings and pair this phone again."
                        404 -> "This Windows receiver is outdated and has no hosted control page. Install the latest Readest Remote Windows receiver ZIP and restart it."
                        else -> "Receiver replied with HTTP $code. Check the Windows receiver and try again."
                    }
                    throw IllegalStateException(detail)
                }
                val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                runOnUiThread {
                    if (remoteWebView === webView) {
                        webView.loadDataWithBaseURL(
                            "https://$host:$port/remote-ui/",
                            html,
                            "text/html",
                            "UTF-8",
                            null,
                        )
                    }
                }
            } catch (error: Exception) {
                val detail = android.text.Html.escapeHtml(error.message ?: "Check the receiver and network connection.")
                runOnUiThread {
                    if (remoteWebView === webView) {
                        webView.loadDataWithBaseURL(
                            null,
                            "<html><meta name='viewport' content='width=device-width, initial-scale=1'><body style='font:16px sans-serif;padding:24px;line-height:1.5'><h2>Controls unavailable</h2><p>$detail</p><button style='min-height:48px;padding:0 18px;font:inherit' onclick='Native.openSettings()'>Open connection settings</button></body></html>",
                            "text/html",
                            "UTF-8",
                            null,
                        )
                    }
                }
            } finally {
                conn?.disconnect()
            }
        }
    }

    private inner class RemoteControlBridge {
        @JavascriptInterface
        fun currentMode(): String = readingMode

        @JavascriptInterface
        fun receiverMode(): String = receiverMode

        @JavascriptInterface
        fun openSettings() {
            runOnUiThread {
                disposeRemoteUi()
                showSettings = true
                renderUi()
                discoverReceivers()
            }
        }

        @JavascriptInterface
        fun command(action: String, payload: String, requestId: String) {
            if (action.length > 64 || payload.length > 1024 || requestId.length > 32) return
            val extraData = try {
                JSONObject(payload)
            } catch (_: Exception) {
                JSONObject()
            }
            if (action == "set_mode") {
                val target = extraData.optString("mode")
                if (target !in setOf(MODE_NORMAL, MODE_AUTOSCROLL, MODE_PARAGRAPH, MODE_SPEED, MODE_TTS)) {
                    return
                }
                extraData.put("from_mode", receiverMode).put("mode", target)
            }
            runOnUiThread {
                sendAction(action, updateStatus = false, extraData = extraData) { succeeded ->
                    if (succeeded && action == "set_mode") {
                        readingMode = extraData.optString("mode", MODE_NORMAL)
                        receiverMode = readingMode
                        prefs.edit().putString(KEY_READING_MODE, receiverMode).apply()
                        syncPinnedNotification()
                    }
                    val result = "window.onRemoteResult&&window.onRemoteResult(" +
                        "${JSONObject.quote(requestId)},${JSONObject.quote(action)},$succeeded," +
                        "${JSONObject.quote(if (succeeded) actionSuccess(action) else "Command failed. Check Readest and the receiver.")});"
                    remoteWebView?.evaluateJavascript(result, null)
                }
            }
        }
    }

    private fun disposeRemoteUi() {
        remoteWebView?.apply {
            stopLoading()
            removeJavascriptInterface("Native")
            destroy()
        }
        remoteWebView = null
    }

    private fun pageButton(
        label: String,
        icon: Int,
        action: String,
        colors: Palette,
        tall: Boolean,
    ): LinearLayout {
        val control = LinearLayout(this).apply {
            orientation = if (tall) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = rounded(if (tall) colors.accent else colors.surface, if (tall) Color.TRANSPARENT else colors.outline, 18)
            isClickable = true
            isFocusable = true
            contentDescription = label
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val iconView = ImageView(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(if (tall) colors.accentText else colors.accent)
            contentDescription = null
        }
        control.addView(iconView, LinearLayout.LayoutParams(dp(if (tall) 42 else 34), dp(if (tall) 42 else 34)).apply {
            if (tall) bottomMargin = dp(6) else marginEnd = dp(8)
        })
        control.addView(TextView(this).apply {
            text = label
            textSize = if (tall) 17f else 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setTextColor(if (tall) colors.accentText else colors.foreground)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        if (tall) {
            var held = false
            var repeatCount = 0
            val repeat = object : Runnable {
                override fun run() {
                    if (!held) return
                    repeatCount++
                    vibrate(control)
                    sendAction(action, updateStatus = repeatCount == 1)
                    handler.postDelayed(this, 330)
                }
            }
            control.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        held = true
                        repeatCount = 0
                        vibrate(control)
                        handler.postDelayed(repeat, 480)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        held = false
                        handler.removeCallbacks(repeat)
                        if (repeatCount == 0) {
                            sendAction(action)
                        }
                        view.performClick()
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        held = false
                        handler.removeCallbacks(repeat)
                        true
                    }
                    else -> true
                }
            }
            control.setOnClickListener { /* Touch handling sends the command. */ }
        } else {
            control.setOnClickListener {
                vibrate(control)
                sendAction(action)
            }
        }
        return control
    }

    private fun iconButton(icon: Int, description: String, colors: Palette, onClick: () -> Unit): ImageView =
        ImageView(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(colors.foreground)
            background = rounded(colors.surface, colors.outline, 14)
            setPadding(dp(11), dp(11), dp(11), dp(11))
            contentDescription = description
            isClickable = true
            isFocusable = true
            setOnClickListener {
                vibrate(this)
                onClick()
            }
        }

    private fun readingModeButton(label: String, mode: String, icon: Int, colors: Palette) =
        LinearLayout(this).apply {
            val selected = readingMode == mode
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rounded(if (selected) colors.accent else colors.surface, if (selected) Color.TRANSPARENT else colors.outline, 14)
            isClickable = true
            isFocusable = true
            isEnabled = !modeRequestPending
            alpha = if (isEnabled) 1f else 0.55f
            contentDescription = "$label reading mode${if (selected) ", selected" else ""}"
            val iconView = ImageView(this@MainActivity).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(if (selected) colors.accentText else colors.accent)
            }
            addView(iconView, LinearLayout.LayoutParams(dp(23), dp(23)))
            addView(TextView(this@MainActivity).apply {
                text = label
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (selected) colors.accentText else colors.foreground)
                gravity = Gravity.CENTER
                maxLines = 1
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
            setOnClickListener {
                if (!modeRequestPending) {
                    vibrate(this)
                    selectReadingMode(mode)
                }
            }
        }

    private fun selectReadingMode(requestedMode: String) {
        val targetMode = if (requestedMode == readingMode && requestedMode != MODE_NORMAL) MODE_NORMAL else requestedMode
        if ((targetMode == readingMode && receiverMode == targetMode) || modeRequestPending) return
        val previousMode = receiverMode
        modeRequestPending = true
        renderUi()
        val modeData = JSONObject()
            .put("from_mode", previousMode)
            .put("mode", targetMode)
        sendAction("set_mode", extraData = modeData) { succeeded ->
            modeRequestPending = false
            if (succeeded) {
                readingMode = targetMode
                receiverMode = targetMode
                prefs.edit().putString(KEY_READING_MODE, receiverMode).apply()
                syncPinnedNotification()
            }
            renderUi()
        }
    }

    private fun weightButton() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)

    private fun actionButton(label: String, description: String, colors: Palette, onClick: () -> Unit) = Button(this).apply {
        text = label
        contentDescription = description
        isAllCaps = false
        textSize = 15f
        setTextColor(colors.foreground)
        backgroundTintList = ColorStateList.valueOf(colors.surface)
        setOnClickListener { vibrate(this); onClick() }
    }

    private fun themeIcon(): Int = when (themeMode) {
        THEME_LIGHT -> R.drawable.ic_theme_light
        THEME_DARK -> R.drawable.ic_theme_dark
        else -> R.drawable.ic_theme_auto
    }

    private fun themeDescription(): String = when (themeMode) {
        THEME_LIGHT -> "App theme: Day. Tap to switch to Night."
        THEME_DARK -> "App theme: Night. Tap to switch to Auto."
        else -> "App theme: Auto. Tap to switch to Day."
    }

    private fun vibrate(source: View? = null) {
        val nativeFeedbackPlayed = source?.performHapticFeedback(
            HapticFeedbackConstants.VIRTUAL_KEY,
            HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING,
        ) == true
        if (nativeFeedbackPlayed) return

        val vibrator = getSystemService(Vibrator::class.java) ?: return
        if (!vibrator.hasVibrator()) return
        try {
            vibrator.vibrate(VibrationEffect.createOneShot(50, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: SecurityException) {
            // Native view haptics remain available if direct vibration is restricted.
        }
    }

    private fun addStatusLine(parent: LinearLayout, colors: Palette, initialText: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDot = View(this).apply { background = circle(colors.muted) }
        row.addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
        status = TextView(this).apply {
            text = initialText
            textSize = 13f
            setTextColor(colors.muted)
        }
        row.addView(status, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        parent.addView(row, topMargin(10))
    }

    private fun field(hintText: String, colors: Palette) = EditText(this).apply {
        hint = hintText
        textSize = 14f
        setSingleLine(true)
        setTextColor(colors.foreground)
        setHintTextColor(colors.muted)
        backgroundTintList = ColorStateList.valueOf(colors.outline)
        setPadding(dp(12), dp(7), dp(12), dp(7))
    }

    private fun sectionLabel(textValue: String, colors: Palette) = TextView(this).apply {
        text = textValue
        textSize = 11f
        letterSpacing = 0.08f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(colors.muted)
    }

    private fun card(colors: Palette) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(13), dp(14), dp(13))
        background = rounded(colors.surface, colors.outline, 18)
    }

    private fun rounded(fill: Int, stroke: Int, radius: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
    }

    private fun circle(fill: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun topMargin(value: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(value) }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun isLight(color: Int): Boolean = Color.red(color) * 299 + Color.green(color) * 587 + Color.blue(color) * 114 > 150000

    private data class Connection(val host: String, val port: Int, val fingerprint: String, val token: String, val deviceId: String)
    private data class DiscoveredReceiver(
        val host: String,
        val hosts: List<String>,
        val port: Int,
        val fingerprint: String,
    )

    private fun connectionDetails(): Connection? {
        val host = (prefs.getString(KEY_HOST, "") ?: "").trim()
        val portText = prefs.getString(KEY_PORT, "") ?: ""
        val port = portText.toIntOrNull()
        val fingerprint = prefs.getString(KEY_FINGERPRINT, "") ?: ""
        val token = readStoredSecret()
        val deviceId = prefs.getString(KEY_DEVICE_ID, "") ?: ""
        if (host.isBlank() || port == null || port !in 1..65535 || fingerprint.isBlank() || token.isBlank() || deviceId.isBlank()) {
            updateStatus("Find the laptop and connect with its 4-8 digit passcode first.", palette.danger)
            return null
        }
        return Connection(host, port, fingerprint, token, deviceId)
    }

    private fun connectWithPasscode(): Boolean {
        if (busy) return false
        val receiver = discoveredReceivers.firstOrNull { it.host == selectedReceiverHost }
            ?: discoveredReceivers.firstOrNull()
        if (receiver == null) {
            updateStatus("Find the laptop on this Wi-Fi before connecting.", palette.danger)
            return false
        }
        val passcode = passcodeInput.text.toString()
        if (passcode.length !in 4..8 || !passcode.all { it in '0'..'9' }) {
            updateStatus("Enter the 4-8 digit passcode set on the laptop.", palette.danger)
            return false
        }
        return startPairing(receiver.hosts, receiver.port, receiver.fingerprint, passcode)
    }

    private fun startPairing(
        hosts: List<String>,
        port: Int,
        fingerprint: String,
        passcode: String,
    ): Boolean {
        setBusy(true)
        updateStatus("Connecting securely to the laptop…", palette.muted)
        val deviceId = prefs.getString(KEY_DEVICE_ID, null) ?: java.util.UUID.randomUUID().toString()
        executor.execute {
            var pairing: Pair<String, String>? = null
            var lastError: Exception? = null
            for (candidateHost in hosts) {
                var conn: HttpURLConnection? = null
                var responseReceived = false
                try {
                    conn = PinnedHttp.open(candidateHost, port, fingerprint, "/pair", preferredWifiNetwork()).apply {
                        requestMethod = "POST"; doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                    }
                    val request = JSONObject().put("passcode", passcode).put("device_id", deviceId)
                        .put("device_name", android.os.Build.MODEL ?: "Android device").toString().toByteArray(Charsets.UTF_8)
                    conn.outputStream.use { it.write(request) }
                    val statusCode = conn.responseCode
                    responseReceived = true
                    val result = JSONObject((if (statusCode in 200..299) conn.inputStream else conn.errorStream).bufferedReader().use { it.readText() })
                    if (statusCode != 200) throw IllegalStateException(result.optString("error", "Pairing rejected"))
                    pairing = candidateHost to result.getString("device_token")
                    break
                } catch (error: Exception) {
                    lastError = error
                    if (responseReceived) break
                } finally {
                    conn?.disconnect()
                }
            }
            val paired = pairing
            if (paired == null) {
                runOnUiThread {
                    setBusy(false)
                    updateStatus(lastError?.message ?: "Pairing failed.", palette.danger)
                }
                return@execute
            }
            val (connectedHost, pairedToken) = paired
            prefs.edit().putString(KEY_HOST, connectedHost).putString(KEY_PORT, port.toString())
                .putString(KEY_FINGERPRINT, fingerprint).putString(KEY_DEVICE_ID, deviceId)
                .putString(KEY_SECRET, encryptSecret(pairedToken)).apply()
            runOnUiThread {
                setBusy(false); showSettings = false; renderUi()
                updateStatus("Connected to the laptop.", palette.success)
            }
        }
        return true
    }

    private fun discoverReceivers() {
        if (discoveryInProgress || !showSettings) return
        discoveryInProgress = true
        discoveryStatus = "Searching this Wi-Fi network…"
        renderUi()
        executor.execute {
            val receivers = linkedMapOf<String, DiscoveredReceiver>()
            var scanError: String? = null
            var multicastLock: WifiManager.MulticastLock? = null
            try {
                val wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager
                val wifiNetwork = preferredWifiNetwork()
                multicastLock = wifiManager
                    ?.createMulticastLock("ReadestRemoteDiscovery")
                multicastLock?.setReferenceCounted(false)
                multicastLock?.acquire()
                DatagramSocket().use { socket ->
                    wifiNetwork?.bindSocket(socket)
                    socket.broadcast = true
                    socket.soTimeout = 200
                    val destinations = linkedSetOf(InetAddress.getByName("255.255.255.255"))
                    wifiManager?.dhcpInfo?.let { dhcp ->
                        if (dhcp.ipAddress != 0 && dhcp.netmask != 0) {
                            val broadcast = dhcp.ipAddress or dhcp.netmask.inv()
                            val bytes = ByteArray(4) { index -> (broadcast ushr (index * 8)).toByte() }
                            destinations.add(InetAddress.getByAddress(bytes))
                        }
                    }
                    val request = DISCOVERY_REQUEST.toByteArray(Charsets.UTF_8)
                    val deadline = android.os.SystemClock.elapsedRealtime() + DISCOVERY_DURATION_MS
                    var nextRequest = 0L
                    while (android.os.SystemClock.elapsedRealtime() < deadline) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now >= nextRequest) {
                            destinations.forEach { destination ->
                                socket.send(DatagramPacket(request, request.size, destination, DISCOVERY_PORT))
                            }
                            nextRequest = now + DISCOVERY_INTERVAL_MS
                        }
                        val responsePacket = DatagramPacket(ByteArray(512), 512)
                        try {
                            socket.receive(responsePacket)
                            parseDiscoveryResponse(responsePacket)?.let { receiver ->
                                val previous = receivers[receiver.fingerprint]
                                receivers[receiver.fingerprint] = if (previous == null) receiver else previous.copy(
                                    hosts = (previous.hosts + receiver.hosts).distinct(),
                                )
                            }
                        } catch (_: SocketTimeoutException) {
                            Unit
                        }
                    }
                }
            } catch (error: java.io.IOException) {
                scanError = error.message ?: "check Wi-Fi access"
            } catch (error: SecurityException) {
                scanError = error.message ?: "local network access was blocked"
            } finally {
                if (multicastLock?.isHeld == true) multicastLock.release()
            }
            val discoveryError = scanError
            runOnUiThread {
                discoveryInProgress = false
                val previousSelection = selectedReceiverHost
                discoveredReceivers = receivers.values.toList()
                selectedReceiverHost = discoveredReceivers.firstOrNull { it.host == previousSelection }?.host
                    ?: discoveredReceivers.firstOrNull()?.host
                discoveryStatus = when {
                    discoveryError != null -> "Network scan failed: $discoveryError"
                    discoveredReceivers.isEmpty() -> "No laptop found. Check same Wi-Fi and Windows Firewall."
                    discoveredReceivers.size == 1 -> "Found your laptop. Enter its 4-8 digit passcode."
                    else -> "Found ${discoveredReceivers.size} laptops. Select yours and enter its passcode."
                }
                renderUi()
            }
        }
    }

    private fun parseDiscoveryResponse(packet: DatagramPacket): DiscoveredReceiver? {
        if (packet.port != DISCOVERY_PORT) return null
        val host = packet.address.hostAddress ?: return null
        return try {
            val response = JSONObject(String(packet.data, packet.offset, packet.length, Charsets.UTF_8))
            val port = response.optInt("port")
            val fingerprint = response.optString("fingerprint")
            if (response.optString("type") != DISCOVERY_TYPE ||
                response.optInt("version") != DISCOVERY_VERSION ||
                port !in 1..65535 ||
                !fingerprint.matches(Regex("[0-9a-fA-F]{64}"))
            ) {
                null
            } else {
                val hosts = linkedSetOf(host)
                response.optJSONArray("hosts")?.let { candidates ->
                    for (index in 0 until minOf(candidates.length(), 16)) {
                        candidates.optString(index).trim().takeIf(::isIpv4Address)?.let(hosts::add)
                    }
                }
                val orderedHosts = prioritizeWifiAddress(hosts.toList())
                DiscoveredReceiver(orderedHosts.first(), orderedHosts, port, fingerprint.lowercase())
            }
        } catch (_: org.json.JSONException) {
            null
        }
    }

    private fun isIpv4Address(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 && parts.all { part ->
            val octet = part.toIntOrNull()
            octet != null && octet in 0..255 && part == octet.toString()
        }
    }

    private fun preferredWifiNetwork(): Network? {
        val connectivity = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        return connectivity.allNetworks.firstOrNull { network ->
            connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    private fun prioritizeWifiAddress(hosts: List<String>): List<String> {
        val dhcp = (applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager)?.dhcpInfo
            ?: return hosts
        if (dhcp.ipAddress == 0 || dhcp.netmask == 0) return hosts
        fun toDhcpAddress(host: String): Int? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val octets = parts.map { part -> part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null }
            return octets.withIndex().fold(0) { value, (index, octet) ->
                value or (octet shl (index * 8))
            }
        }
        return hosts.withIndex().sortedBy { (_, host) ->
            val address = toDhcpAddress(host)
            address == null || (address and dhcp.netmask) != (dhcp.ipAddress and dhcp.netmask)
        }.map { it.value }
    }

    private fun readStoredSecret(): String = try {
        prefs.getString(KEY_SECRET, null)?.let(::decryptSecret) ?: ""
    } catch (_: Exception) {
        prefs.edit().remove(KEY_SECRET).apply(); ""
    }

    private fun hasSavedPairing(): Boolean {
        val host = prefs.getString(KEY_HOST, "") ?: ""
        val port = (prefs.getString(KEY_PORT, "") ?: "").toIntOrNull()
        return host.isNotBlank() && port != null && port in 1..65535 && readStoredSecret().isNotBlank() &&
            !(prefs.getString(KEY_FINGERPRINT, "") ?: "").isBlank() && !(prefs.getString(KEY_DEVICE_ID, "") ?: "").isBlank()
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }

    private fun encryptSecret(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(cipher.iv + encrypted)
    }

    private fun decryptSecret(value: String): String {
        val combined = Base64.getDecoder().decode(value)
        val iv = combined.copyOfRange(0, 12)
        val encrypted = combined.copyOfRange(12, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }

    private fun sendAction(
        action: String,
        updateStatus: Boolean = true,
        extraData: JSONObject? = null,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        if (action in setOf("rsvp_previous", "rsvp_next", "rsvp_previous_chapter", "rsvp_next_chapter")) {
            // RSVP captures the arrow keys, so navigation exits the overlay first.
            // Keep the phone's mode indicator aligned with the reader afterward.
            readingMode = MODE_NORMAL
            receiverMode = MODE_NORMAL
            prefs.edit().putString(KEY_READING_MODE, receiverMode).apply()
            renderUi()
        }
        val details = connectionDetails() ?: run {
            onResult?.invoke(false)
            return
        }
        if (updateStatus) updateStatus(actionStatus(action), palette.muted)
        executor.execute {
            var conn: HttpURLConnection? = null
            try {
                val (host, port, fingerprint, token, deviceId) = details
                conn = (PinnedHttp.open(host, port, fingerprint, "/turn", preferredWifiNetwork())).apply {
                    requestMethod = "POST"
                    connectTimeout = 3000
                    readTimeout = 3000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("X-Device-Token", token)
                    setRequestProperty("X-Device-Id", deviceId)
                }
                val payload = JSONObject().put("action", action)
                extraData?.keys()?.forEach { key -> payload.put(key, extraData.get(key)) }
                val body = payload.toString().toByteArray(Charsets.UTF_8)
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                runOnUiThread {
                    if (updateStatus) {
                        when {
                            code == 200 -> updateStatus(actionSuccess(action), palette.success)
                            code == 401 -> updateStatus("Receiver reached, but the secret does not match.", palette.danger)
                            code == 409 -> updateStatus("Open Readest and focus the reader window, then retry.", palette.danger)
                            code == 400 -> updateStatus("Receiver rejected this action. Restart receiver.py to load the updated controls.", palette.danger)
                            else -> updateStatus("Receiver replied with HTTP $code.", palette.danger)
                        }
                    }
                    onResult?.invoke(code == 200)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (updateStatus) updateStatus(connectionError(e), palette.danger)
                    onResult?.invoke(false)
                }
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun actionStatus(action: String) = when (action) {
        "set_mode" -> "Switching Readest reading mode…"
        "enter_autoscroll" -> "Switching Readest to scrolled Auto Scroll…"
        "autoscroll_to_paragraph" -> "Switching to paragraph reading…"
        "paragraph_to_speed" -> "Starting speed reading…"
        "speed_to_normal" -> "Closing speed reading…"
        "autoscroll_slower" -> "Reducing Auto Scroll speed…"
        "autoscroll_faster" -> "Increasing Auto Scroll speed…"
        "speed_slower" -> "Reducing WPM…"
        "speed_faster" -> "Increasing WPM…"
        "rsvp_previous_word" -> "Moving to the previous word…"
        "rsvp_next_word" -> "Moving to the next word…"
        "rsvp_back_15" -> "Jumping back 15 words…"
        "rsvp_forward_15" -> "Jumping forward 15 words…"
        "rsvp_audio_toggle" -> "Toggling Readest audio…"
        "rsvp_audio_rate" -> "Changing Readest audio speed…"
        "rsvp_settings_toggle" -> "Opening Readest Speed Reading settings…"
        "rsvp_font_smaller" -> "Decreasing Speed Reading font size…"
        "rsvp_font_larger" -> "Increasing Speed Reading font size…"
        "font_smaller" -> "Decreasing Readest font size…"
        "font_larger" -> "Increasing Readest font size…"
        "font_reset" -> "Resetting Readest zoom…"
        "fullscreen" -> "Toggling Readest full screen…"
        "launch_readest" -> "Starting or focusing Readest…"
        "close_readest" -> "Closing Readest…"
        "key_up" -> "Moving up in the Readest dialog…"
        "key_down" -> "Moving down in the Readest dialog…"
        "key_enter" -> "Confirming the Readest dialog selection…"
        "key_escape" -> "Closing or cancelling the Readest dialog…"
        "autoscroll_pause", "speed_pause" -> "Toggling reading playback…"
        "rsvp_previous", "rsvp_next" -> "Turning page in speed reading…"
        "rsvp_previous_chapter", "rsvp_next_chapter" -> "Changing chapter in speed reading…"
        "previous" -> "Turning to previous page…"
        "next" -> "Turning to next page…"
        "previous_chapter" -> "Going to previous chapter…"
        "next_chapter" -> "Going to next chapter…"
        else -> "Changing Readest theme mode…"
    }

    private fun actionSuccess(action: String) = when (action) {
        "set_mode" -> "Readest reading mode updated."
        "enter_autoscroll" -> "Auto Scroll started."
        "autoscroll_to_paragraph" -> "Paragraph reading started."
        "paragraph_to_speed" -> "Speed reading started."
        "speed_to_normal" -> "Speed reading closed."
        "previous" -> "Previous page command sent."
        "next" -> "Next page command sent."
        "previous_chapter" -> "Previous chapter command sent."
        "next_chapter" -> "Next chapter command sent."
        "rsvp_previous_word" -> "Previous word command sent."
        "rsvp_next_word" -> "Next word command sent."
        "rsvp_back_15" -> "15-word backward jump sent."
        "rsvp_forward_15" -> "15-word forward jump sent."
        "rsvp_audio_toggle" -> "Readest audio toggled."
        "rsvp_audio_rate" -> "Readest audio speed changed."
        "rsvp_settings_toggle" -> "Speed Reading settings opened."
        "rsvp_font_smaller" -> "Speed Reading font decreased."
        "rsvp_font_larger" -> "Speed Reading font increased."
        "font_smaller" -> "Readest font size decreased."
        "font_larger" -> "Readest font size increased."
        "font_reset" -> "Readest zoom reset."
        "fullscreen" -> "Readest full screen toggled."
        "launch_readest" -> "Readest opened or focused."
        "close_readest" -> "Readest close request sent."
        "key_up", "key_down", "key_enter", "key_escape" -> "Readest dialog key sent."
        else -> "Readest theme mode cycled."
    }

    private fun connectionError(error: Exception): String = when (error) {
        is java.net.UnknownHostException -> "Laptop address not found. Check its Wi-Fi IP."
        is java.net.SocketTimeoutException -> "No reply. Check Wi-Fi, receiver, and firewall."
        else -> {
            val host = prefs.getString(KEY_HOST, "") ?: ""
            val port = prefs.getString(KEY_PORT, "18765") ?: "18765"
            "Could not reach $host:$port (${error.javaClass.simpleName}). Check the saved laptop IP, Wi-Fi, and firewall."
        }
    }

    private fun updateStatus(message: String, color: Int) {
        if (::status.isInitialized) {
            status.text = message
            status.setTextColor(color)
            statusDot.background = circle(color)
        }
    }

    private fun setBusy(value: Boolean) {
        busy = value
        if (::connectButton.isInitialized) connectButton.isEnabled = !value
    }

    private fun togglePinnedNotification() {
        if (prefs.getBoolean(KEY_NOTIFICATION_PINNED, false)) {
            prefs.edit().putBoolean(KEY_NOTIFICATION_PINNED, false).apply()
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(RemoteControlNotification.NOTIFICATION_ID)
            renderUi()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            return
        }
        prefs.edit().putBoolean(KEY_NOTIFICATION_PINNED, true).apply()
        syncPinnedNotification()
        renderUi()
    }

    private fun syncPinnedNotification() {
        if (!prefs.getBoolean(KEY_NOTIFICATION_PINNED, false)) return
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        RemoteControlNotification.show(this, receiverMode)
    }

    @Deprecated("Use Activity Result APIs")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_NOTIFICATIONS) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean(KEY_NOTIFICATION_PINNED, true).apply()
            syncPinnedNotification()
            renderUi()
        } else {
            updateStatus("Allow notifications to pin controls outside the app.", palette.danger)
        }
    }

    override fun onResume() {
        super.onResume()
        val storedMode = prefs.getString(KEY_READING_MODE, MODE_NORMAL) ?: MODE_NORMAL
        if (storedMode != receiverMode) {
            receiverMode = storedMode
            readingMode = storedMode
            renderUi()
        }
        syncPinnedNotification()
    }

    @Deprecated("Use the back gesture to return from connection settings")
    override fun onBackPressed() {
        if (showSettings && hasSavedPairing()) {
            showSettings = false
            renderUi()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        disposeRemoteUi()
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val THEME_AUTO = "auto"
        private const val THEME_LIGHT = "light"
        private const val THEME_DARK = "dark"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val MODE_NORMAL = "normal"
        private const val MODE_AUTOSCROLL = "autoscroll"
        private const val MODE_PARAGRAPH = "paragraph"
        private const val MODE_SPEED = "speed"
        private const val MODE_TTS = "tts"
        private const val KEY_READING_MODE = "reading_mode"
        private const val KEY_NOTIFICATION_PINNED = "notification_pinned"
        private const val REQUEST_NOTIFICATIONS = 18766
        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"
        private const val KEY_SECRET = "secret_encrypted"
        private const val KEY_ALIAS = "readest_remote_pairing_key"
        private const val KEY_FINGERPRINT = "receiver_fingerprint"
        private const val KEY_DEVICE_ID = "device_id"
        private const val DISCOVERY_PORT = 18767
        private const val DISCOVERY_REQUEST = "readest-remote-discovery-v1"
        private const val DISCOVERY_TYPE = "readest-remote-discovery"
        private const val DISCOVERY_VERSION = 1
        private const val DISCOVERY_DURATION_MS = 2500L
        private const val DISCOVERY_INTERVAL_MS = 500L
    }
}
