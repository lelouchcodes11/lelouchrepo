package com.lelouch.tmplayer

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lelouch.tmplayer.mtproto.PhoneAuthResult
import com.lelouch.tmplayer.mtproto.QrLoginState
import com.lelouch.tmplayer.mtproto.TelegramChat
import com.lelouch.tmplayer.mtproto.TelegramClient
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure programmatic Android Settings UI for TMPlayer (works cleanly on both Android CloudStream
 * and CloudStream Desktop's AndroidDialogHost without XML inflation dependencies):
 *
 * 1. Signed-out state:
 *    - Seamless QR Code login (default — identical to dracu-lah/TMPlayer) with live auto-polling
 *      and automatic QR refresh
 *    - Seamless Phone Number + Telegram Code login (ideal on phones where you can't scan your own screen)
 *    - Full Telegram 2FA Cloud Password (SRP) unlock step
 *    - Optional API Override section ONLY shown when built without baked TG_API_ID / TG_API_HASH
 * 2. Signed-in state:
 *    - Account summary + Log Out button
 *    - Live-searchable Telegram chat/channel/Saved Messages picker
 *    - Each checked chat becomes 1 horizontal catalog row on CloudStream's Home screen
 */
internal object TMPlayerSettingsDialog {

    fun show(context: Context) {
        val prefs = TMPlayerPrefs(context)
        val client = TelegramClient(prefs)
        val mainHandler = Handler(Looper.getMainLooper())
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "tmplayer-settings").apply { isDaemon = true }
        }
        val alive = AtomicBoolean(true)

        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        fun dp(v: Int): Int = (v * density).toInt()

        val rootContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#181C24"))
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }

        val scroll = ScrollView(context).apply {
            setBackgroundColor(Color.parseColor("#181C24"))
            addView(
                rootContainer,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }

        var dialogRef: AlertDialog? = null
        var qrPollGeneration = 0

        fun runOnUi(block: () -> Unit) {
            if (!alive.get()) return
            mainHandler.post {
                if (alive.get()) {
                    runCatching { block() }
                }
            }
        }

        fun runBg(block: () -> Unit) {
            if (!alive.get()) return
            executor.execute {
                if (alive.get()) {
                    runCatching { block() }
                }
            }
        }

        fun toast(msg: String) {
            runOnUi {
                runCatching { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
            }
        }

        fun makeLabel(text: String, sizeSp: Float = 14f, bold: Boolean = false, color: Int = Color.WHITE): TextView =
            TextView(context).apply {
                this.text = text
                textSize = sizeSp
                setTextColor(color)
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            }

        fun makeButton(label: String, onClick: () -> Unit): Button =
            Button(context).apply {
                text = label
                setOnClickListener { onClick() }
            }

        lateinit var renderLoggedInView: () -> Unit
        lateinit var renderLoginView: () -> Unit
        lateinit var render2FaView: (String?) -> Unit

        render2FaView = { hint ->
            qrPollGeneration++
            rootContainer.removeAllViews()
            rootContainer.addView(makeLabel("Two-Step Verification (2FA)", 17f, bold = true))
            val hintText = if (!hint.isNullOrBlank()) "Password hint: $hint" else "Enter your Telegram Cloud Password"
            rootContainer.addView(
                makeLabel(hintText, 13f, color = Color.LTGRAY).apply { setPadding(0, dp(6), 0, dp(10)) },
            )

            val pwInput = EditText(context).apply {
                this.hint = "Cloud Password"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
            }
            rootContainer.addView(pwInput)

            val statusLabel = makeLabel("", 12f, color = Color.parseColor("#FFB74D")).apply {
                setPadding(0, dp(6), 0, dp(8))
            }
            rootContainer.addView(statusLabel)

            val btnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            val unlockBtn = makeButton("Unlock & Sign In") {
                val pw = pwInput.text?.toString().orEmpty()
                if (pw.isEmpty()) {
                    statusLabel.text = "Please enter your 2FA password."
                    return@makeButton
                }
                statusLabel.text = "Verifying 2FA password..."
                runBg {
                    runCatching { client.signInWith2FaPassword(pw) }
                        .onSuccess { user ->
                            runOnUi {
                                toast("Signed in as ${user.displayName}")
                                renderLoggedInView()
                            }
                        }
                        .onFailure { err ->
                            runOnUi { statusLabel.text = "2FA failed: ${err.message}" }
                        }
                }
            }
            val backBtn = makeButton("Back") { renderLoginView() }
            btnRow.addView(unlockBtn)
            btnRow.addView(backBtn)
            rootContainer.addView(btnRow)
        }

        renderLoginView = {
            qrPollGeneration++
            val myGen = qrPollGeneration
            rootContainer.removeAllViews()

            rootContainer.addView(makeLabel("TMPlayer — Telegram Sign In", 17f, bold = true))
            rootContainer.addView(
                makeLabel(
                    "Connect directly to your Telegram account (no intermediary servers). " +
                        "Scan the QR code with Telegram on your phone or sign in with your phone number.",
                    12f,
                    color = Color.LTGRAY,
                ).apply { setPadding(0, dp(4), 0, dp(10)) },
            )

            val statusLabel = makeLabel("", 12f, color = Color.parseColor("#81D4FA")).apply {
                setPadding(0, dp(4), 0, dp(8))
            }

            // Optional API credentials box ONLY when the .cs3 was compiled without TG_API_ID / TG_API_HASH
            if (!prefs.hasBakedCredentials()) {
                val apiBox = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(8), dp(10), dp(10))
                    setBackgroundColor(Color.parseColor("#22303C"))
                }
                apiBox.addView(
                    makeLabel(
                        "Developer Build Notice: TG_API_ID / TG_API_HASH were not baked into this build. " +
                            "Enter your credentials from my.telegram.org/apps (or rebuild with local.properties):",
                        11f,
                        color = Color.parseColor("#FFD54F"),
                    ),
                )
                val apiIdField = EditText(context).apply {
                    hint = "Telegram API ID (numeric)"
                    inputType = InputType.TYPE_CLASS_NUMBER
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.GRAY)
                    if (prefs.apiId() > 0) setText(prefs.apiId().toString())
                }
                val apiHashField = EditText(context).apply {
                    hint = "Telegram API Hash (32 hex chars)"
                    inputType = InputType.TYPE_CLASS_TEXT
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.GRAY)
                    if (prefs.apiHash().isNotBlank()) setText(prefs.apiHash())
                }
                val saveApiBtn = makeButton("Save API Credentials") {
                    val id = apiIdField.text?.toString()?.trim()?.toIntOrNull() ?: 0
                    val hash = apiHashField.text?.toString()?.trim().orEmpty()
                    if (id <= 0 || hash.length < 16) {
                        statusLabel.text = "Enter a valid numeric API ID and 32-character API Hash."
                    } else {
                        prefs.saveApiOverride(id, hash)
                        toast("API credentials saved")
                        renderLoginView()
                    }
                }
                apiBox.addView(apiIdField)
                apiBox.addView(apiHashField)
                apiBox.addView(saveApiBtn)
                rootContainer.addView(apiBox)
            }

            val qrPanel = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(10), 0, dp(8))
            }
            val phonePanel = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                setPadding(0, dp(10), 0, dp(8))
            }

            // Mode switcher buttons
            val tabRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, dp(4))
            }
            val qrTabBtn = makeButton("QR Code (TMPlayer)") {
                qrPanel.visibility = View.VISIBLE
                phonePanel.visibility = View.GONE
            }
            val phoneTabBtn = makeButton("Phone Number") {
                qrPanel.visibility = View.GONE
                phonePanel.visibility = View.VISIBLE
            }
            tabRow.addView(qrTabBtn)
            tabRow.addView(phoneTabBtn)
            rootContainer.addView(tabRow)
            rootContainer.addView(statusLabel)

            // ---- QR Code Panel ----
            val qrImage = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(240), dp(240)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            }
            qrPanel.addView(qrImage)
            qrPanel.addView(
                makeLabel(
                    "1. Open Telegram on your phone\n" +
                        "2. Go to Settings -> Devices -> Link Desktop Device\n" +
                        "3. Point your camera at this QR code",
                    12f,
                    color = Color.LTGRAY,
                ).apply { setPadding(0, dp(10), 0, dp(8)) },
            )

            fun pollQrOnce() {
                if (!alive.get() || myGen != qrPollGeneration) return
                runBg {
                    runCatching { client.exportQrLoginToken() }
                        .onSuccess { state ->
                            runOnUi {
                                if (myGen != qrPollGeneration) return@runOnUi
                                when (state) {
                                    is QrLoginState.Token -> {
                                        val bmp = renderQrBitmap(state.loginUrl, 320)
                                        qrImage.setImageBitmap(bmp)
                                        statusLabel.text = "Waiting for QR scan in Telegram..."
                                        mainHandler.postDelayed({ pollQrOnce() }, 2500L)
                                    }
                                    is QrLoginState.Authorized -> {
                                        toast("Signed in as ${state.user.displayName}")
                                        renderLoggedInView()
                                    }
                                    is QrLoginState.NeedPassword -> {
                                        render2FaView(state.hint)
                                    }
                                }
                            }
                        }
                        .onFailure { err ->
                            runOnUi {
                                if (myGen != qrPollGeneration) return@runOnUi
                                statusLabel.text = err.message ?: "Could not load QR code"
                            }
                        }
                }
            }

            qrPanel.addView(
                makeButton("Refresh QR Code") {
                    statusLabel.text = "Requesting fresh QR code..."
                    pollQrOnce()
                },
            )
            rootContainer.addView(qrPanel)

            // ---- Phone Number + Code Panel ----
            var activePhoneHash = ""
            val phoneInput = EditText(context).apply {
                hint = "Phone number with country code (e.g. +919876543210)"
                inputType = InputType.TYPE_CLASS_PHONE
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
            }
            val codeInput = EditText(context).apply {
                hint = "5-digit code from Telegram app"
                inputType = InputType.TYPE_CLASS_NUMBER
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
                visibility = View.GONE
            }
            lateinit var verifyCodeBtn: Button
            val sendCodeBtn = makeButton("Send Telegram Login Code") {
                val phone = phoneInput.text?.toString()?.trim().orEmpty()
                if (phone.length < 7) {
                    statusLabel.text = "Enter your full phone number including country code (+...)."
                    return@makeButton
                }
                statusLabel.text = "Sending login code to your Telegram app..."
                runBg {
                    runCatching { client.sendPhoneCode(phone) }
                        .onSuccess { hash ->
                            runOnUi {
                                if (hash.isEmpty()) {
                                    toast("Signed in!")
                                    renderLoggedInView()
                                } else {
                                    activePhoneHash = hash
                                    codeInput.visibility = View.VISIBLE
                                    verifyCodeBtn.visibility = View.VISIBLE
                                    statusLabel.text = "Code sent! Check your official Telegram app and enter it below."
                                }
                            }
                        }
                        .onFailure { err ->
                            runOnUi { statusLabel.text = "Send code failed: ${err.message}" }
                        }
                }
            }
            verifyCodeBtn = makeButton("Verify Code & Sign In") {
                val phone = phoneInput.text?.toString()?.trim().orEmpty()
                val code = codeInput.text?.toString()?.trim().orEmpty()
                if (code.isEmpty() || activePhoneHash.isEmpty()) {
                    statusLabel.text = "Enter the 5-digit code from Telegram first."
                    return@makeButton
                }
                statusLabel.text = "Signing in..."
                runBg {
                    runCatching { client.signInWithCode(phone, activePhoneHash, code) }
                        .onSuccess { res ->
                            runOnUi {
                                when (res) {
                                    is PhoneAuthResult.Authorized -> {
                                        toast("Signed in as ${res.user.displayName}")
                                        renderLoggedInView()
                                    }
                                    is PhoneAuthResult.NeedPassword -> render2FaView(res.hint)
                                }
                            }
                        }
                        .onFailure { err ->
                            runOnUi { statusLabel.text = "Sign in failed: ${err.message}" }
                        }
                }
            }.apply { visibility = View.GONE }

            phonePanel.addView(phoneInput)
            phonePanel.addView(sendCodeBtn)
            phonePanel.addView(codeInput)
            phonePanel.addView(verifyCodeBtn)
            rootContainer.addView(phonePanel)

            // Auto-start QR code generation if credentials are ready
            if (prefs.apiId() > 0 && prefs.apiHash().length >= 16) {
                statusLabel.text = "Connecting to Telegram..."
                pollQrOnce()
            } else {
                statusLabel.text = "Set API credentials above to generate a Telegram login QR code."
            }
        }

        renderLoggedInView = {
            qrPollGeneration++
            rootContainer.removeAllViews()

            val userSummary = prefs.loadUserSummary() ?: "Telegram Account"
            rootContainer.addView(makeLabel("TMPlayer — Connected", 17f, bold = true))
            val accountRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(10))
            }
            val accountLabel = makeLabel("Signed in as: $userSummary", 13f, color = Color.parseColor("#81C784")).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val logoutBtn = makeButton("Log Out") {
                runBg {
                    runCatching { client.logOut() }
                    runOnUi {
                        toast("Logged out of Telegram")
                        renderLoginView()
                    }
                }
            }
            accountRow.addView(accountLabel)
            accountRow.addView(logoutBtn)
            rootContainer.addView(accountRow)

            val tmdbToggle = CheckBox(context).apply {
                text = "TMDB HD Posters, Backdrops, Cast & Ratings"
                setTextColor(Color.WHITE)
                isChecked = prefs.isTmdbEnabled()
                setPadding(dp(4), dp(4), dp(4), dp(10))
                setOnCheckedChangeListener { _, checked ->
                    prefs.setTmdbEnabled(checked)
                }
            }
            rootContainer.addView(tmdbToggle)

            rootContainer.addView(makeLabel("Select Chats for Home Catalog Rows", 15f, bold = true))
            rootContainer.addView(
                makeLabel(
                    "Each checked chat becomes one horizontal catalog row on CloudStream's Home screen.",
                    12f,
                    color = Color.LTGRAY,
                ).apply { setPadding(0, dp(2), 0, dp(8)) },
            )

            val selectedMap = LinkedHashMap<String, TelegramChat>()
            for (c in prefs.loadSelectedChats()) {
                selectedMap[c.storageKey] = c
            }

            val countLabel = makeLabel("", 12f, color = Color.parseColor("#81D4FA")).apply {
                setPadding(0, dp(2), 0, dp(6))
            }
            fun updateCountLabel() {
                val n = selectedMap.size
                countLabel.text = if (n == 0) {
                    "No chats selected yet."
                } else {
                    "$n chat${if (n == 1) "" else "s"} selected -> $n horizontal Home row${if (n == 1) "" else "s"}"
                }
            }
            updateCountLabel()
            rootContainer.addView(countLabel)

            val filterInput = EditText(context).apply {
                hint = "Filter chats, channels, or Saved Messages..."
                inputType = InputType.TYPE_CLASS_TEXT
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
            }
            rootContainer.addView(filterInput)

            val chatListContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, dp(8))
            }
            var loadedChats: List<TelegramChat> = emptyList()

            fun rebuildChatCheckboxes() {
                chatListContainer.removeAllViews()
                val q = filterInput.text?.toString()?.trim().orEmpty()
                val filtered = if (q.isEmpty()) {
                    loadedChats
                } else {
                    loadedChats.filter {
                        it.title.contains(q, ignoreCase = true) ||
                            it.username?.contains(q, ignoreCase = true) == true ||
                            it.typeLabel.contains(q, ignoreCase = true)
                    }
                }
                if (filtered.isEmpty()) {
                    chatListContainer.addView(
                        makeLabel(
                            if (loadedChats.isEmpty()) "Loading your Telegram chats..." else "No chats match \"$q\"",
                            12f,
                            color = Color.LTGRAY,
                        ),
                    )
                    return
                }
                for (chat in filtered) {
                    val badge = if (chat.typeLabel.isNotBlank()) " [${chat.typeLabel}]" else ""
                    val handle = if (!chat.username.isNullOrBlank()) " (@${chat.username})" else ""
                    val cb = CheckBox(context).apply {
                        text = "${chat.title}$handle$badge"
                        setTextColor(Color.WHITE)
                        isChecked = selectedMap.containsKey(chat.storageKey)
                        setPadding(dp(4), dp(6), dp(4), dp(6))
                        setOnCheckedChangeListener { _, checked ->
                            if (checked) {
                                selectedMap[chat.storageKey] = chat
                            } else {
                                selectedMap.remove(chat.storageKey)
                            }
                            prefs.saveSelectedChats(selectedMap.values.toList())
                            updateCountLabel()
                        }
                    }
                    chatListContainer.addView(cb)
                }
            }

            filterInput.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) = rebuildChatCheckboxes()
            })

            fun fetchChats() {
                chatListContainer.removeAllViews()
                chatListContainer.addView(makeLabel("Loading chats from Telegram...", 12f, color = Color.LTGRAY))
                runBg {
                    runCatching {
                        val me = runCatching { client.getMe() }.getOrNull()
                        val dialogs = client.getDialogs(limit = 100)
                        me to dialogs
                    }.onSuccess { (me, dialogs) ->
                        runOnUi {
                            if (me != null) {
                                accountLabel.text = "Signed in as: ${me.displayName}" +
                                    (me.username?.let { " (@$it)" } ?: "")
                            }
                            loadedChats = dialogs
                            rebuildChatCheckboxes()
                        }
                    }.onFailure { err ->
                        runOnUi {
                            chatListContainer.removeAllViews()
                            chatListContainer.addView(
                                makeLabel("Failed to load chats: ${err.message}", 12f, color = Color.parseColor("#EF9A9A")),
                            )
                        }
                    }
                }
            }

            val actionRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            actionRow.addView(makeButton("Refresh Chats") { fetchChats() })
            actionRow.addView(
                makeButton("Clear Selection") {
                    selectedMap.clear()
                    prefs.saveSelectedChats(emptyList())
                    updateCountLabel()
                    rebuildChatCheckboxes()
                },
            )
            rootContainer.addView(actionRow)
            rootContainer.addView(chatListContainer)

            fetchChats()
        }

        if (client.isLoggedIn()) {
            renderLoggedInView()
        } else {
            renderLoginView()
        }

        dialogRef = AlertDialog.Builder(context)
            .setTitle("TMPlayer Settings")
            .setView(scroll)
            .setPositiveButton("Save & Close") { d, _ -> d.dismiss() }
            .setOnDismissListener {
                alive.set(false)
                qrPollGeneration++
                executor.shutdownNow()
                runCatching { client.closeAll() }
            }
            .create()
        dialogRef.show()
    }

    /** Generates a crisp black-on-white QR code [Bitmap] with a 4-module quiet zone. */
    internal fun renderQrBitmap(content: String, sizePx: Int = 320): Bitmap {
        val qr = MiniQrCode.encodeText(content)
        val border = 4
        val modules = qr.size + border * 2
        val scale = maxOf(1, sizePx / modules)
        val imgSize = modules * scale
        val pixels = IntArray(imgSize * imgSize) { Color.WHITE }

        for (y in 0 until qr.size) {
            for (x in 0 until qr.size) {
                if (qr.getModule(x, y)) {
                    val startY = (y + border) * scale
                    val startX = (x + border) * scale
                    for (dy in 0 until scale) {
                        val rowOffset = (startY + dy) * imgSize + startX
                        for (dx in 0 until scale) {
                            pixels[rowOffset + dx] = Color.BLACK
                        }
                    }
                }
            }
        }

        val bmp = Bitmap.createBitmap(imgSize, imgSize, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, imgSize, 0, 0, imgSize, imgSize)
        return bmp
    }
}
