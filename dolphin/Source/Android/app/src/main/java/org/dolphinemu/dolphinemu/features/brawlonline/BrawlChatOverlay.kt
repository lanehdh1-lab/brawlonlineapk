// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.features.brawlonline.setup.BrawlSetupNative
import org.json.JSONObject
import kotlin.math.min

/**
 * The online chat on a phone. Dolphin draws its chat window with ImGui, which on Android gets no
 * touches and no keyboard, so the window there could be read but not typed in or folded (the
 * native side no longer draws it on Android). This is the same chat (Online::Chat: the room's or
 * the match's group, end-to-end encrypted as on desktop) as Android views over the game:
 *  - a Chat button with the unread count, shown while there is a chat;
 *  - a one-line popup for a new message while the panel is closed;
 *  - the panel: the messages, quick chat, and a text box that opens the Android keyboard.
 * Minimize with the arrow, a swipe down on the panel's title, or Back. The game keeps running
 * while the panel is open.
 */
class BrawlChatOverlay(private val activity: AppCompatActivity, parent: FrameLayout) {
    private val root: View = LayoutInflater.from(activity).inflate(R.layout.overlay_brawl_chat, parent, false)
    private val button: MaterialButton = root.findViewById(R.id.brawl_chat_button)
    private val popup: TextView = root.findViewById(R.id.brawl_chat_popup)
    private val panel: View = root.findViewById(R.id.brawl_chat_panel)
    private val header: View = root.findViewById(R.id.brawl_chat_header)
    private val title: TextView = root.findViewById(R.id.brawl_chat_title)
    private val scroll: ScrollView = root.findViewById(R.id.brawl_chat_scroll)
    private val linesView: TextView = root.findViewById(R.id.brawl_chat_lines)
    private val quick: LinearLayout = root.findViewById(R.id.brawl_chat_quick)
    private val hint: TextView = root.findViewById(R.id.brawl_chat_hint)
    private val input: EditText = root.findViewById(R.id.brawl_chat_input)

    private var serial = 0L
    private var group = -1L
    private var active = false
    private var lastSeenId = 0L      // newest line id the player has seen in the panel
    private var lastPoppedId = 0L    // newest message shown in the popup
    private var unread = 0
    private var popupJob: Job? = null
    private var quickLoaded = false

    /** The text box has the keyboard: key events are text, not controller buttons. */
    val isTyping: Boolean get() = panel.visibility == View.VISIBLE && input.hasFocus()

    init {
        // Over the game and its touch controls; the empty parts pass touches through.
        parent.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.isClickable = false
        panel.isClickable = true  // the panel itself is not part of the touch controls
        // The window draws edge to edge, so it does not shrink for the keyboard: the game keeps its
        // size and the panel moves up by the keyboard's height (insets listener below).
        activity.window.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        )

        button.setOnClickListener { if (panel.visibility == View.VISIBLE) closePanel() else openPanel() }
        popup.setOnClickListener { openPanel() }
        root.findViewById<View>(R.id.brawl_chat_minimize).setOnClickListener { closePanel() }
        root.findViewById<View>(R.id.brawl_chat_send).setOnClickListener { send(input.text.toString()) }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                send(input.text.toString()); true
            } else false
        }
        // A swipe down on the title minimizes, like a bottom sheet.
        val swipe = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 != null && e2.y - e1.y > 60 && vy > 0) { closePanel(); return true }
                return false
            }
        })
        header.setOnTouchListener { _, e -> swipe.onTouchEvent(e) }

        // The panel sits above the keyboard (the game's window does not resize for it).
        ViewCompat.setOnApplyWindowInsetsListener(panel) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            v.updateLayoutParams<ViewGroup.MarginLayoutParams> { bottomMargin = dp(8) + ime }
            insets
        }
        // Narrow screens: at most most of the width.
        root.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val width = min(dp(360), ((r - l) * 0.6f).toInt())
            if (panel.layoutParams.width != width) panel.updateLayoutParams { this.width = width }
        }

        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val json = withContext(Dispatchers.IO) {
                        runCatching { BrawlSetupNative.chatView(serial) }.getOrDefault("")
                    }
                    if (json.isNotEmpty()) runCatching { update(JSONObject(json)) }
                    delay(POLL_MS)
                }
            }
        }
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun update(view: JSONObject) {
        serial = view.optLong("serial")
        active = view.optBoolean("active") && !view.optBoolean("disabled")
        val newGroup = view.optLong("group")
        val lines = view.optJSONArray("lines")
        var newestId = 0L
        var newest: JSONObject? = null
        for (i in 0 until (lines?.length() ?: 0)) {
            val l = lines!!.getJSONObject(i)
            if (l.optString("kind") == "message" && l.optLong("id") > newestId) {
                newestId = l.optLong("id"); newest = l
            }
        }
        if (newGroup != group) {
            // A new room or match: its earlier lines are not news.
            group = newGroup
            lastSeenId = newestId
            lastPoppedId = newestId
            unread = 0
        }

        title.text = view.optString("title").ifEmpty { activity.getString(R.string.netplay_chat_label) }
        linesView.text = render(lines)
        if (panel.visibility == View.VISIBLE) {
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            lastSeenId = maxOf(lastSeenId, newestId)
            unread = 0
        } else {
            unread = (0 until (lines?.length() ?: 0)).count {
                val l = lines!!.getJSONObject(it)
                l.optString("kind") == "message" && l.optLong("id") > lastSeenId
            }
            if (newest != null && newestId > lastPoppedId) {
                lastPoppedId = newestId
                showPopup("${newest.optString("name")}: ${newest.optString("text")}")
            }
        }

        if (!active) {
            closePanel()
            button.visibility = View.GONE
            popup.visibility = View.GONE
        } else {
            button.visibility = View.VISIBLE
            if (!quickLoaded) loadQuickChat()
        }
        button.text = if (unread > 0) "${activity.getString(R.string.netplay_chat_label)}  $unread" else activity.getString(R.string.netplay_chat_label)
    }

    private fun render(lines: org.json.JSONArray?): CharSequence {
        val out = SpannableStringBuilder()
        for (i in 0 until (lines?.length() ?: 0)) {
            val l = lines!!.getJSONObject(i)
            if (out.isNotEmpty()) out.append('\n')
            when (l.optString("kind")) {
                "system" -> {
                    val start = out.length
                    out.append(l.optString("text"))
                    out.setSpan(StyleSpan(Typeface.ITALIC), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(ForegroundColorSpan(Color.GRAY), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                else -> {
                    val start = out.length
                    out.append(l.optString("name").ifEmpty { "?" }).append(": ")
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(ForegroundColorSpan(COLORS[l.optInt("color") and 3]), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.append(l.optString("text"))
                }
            }
        }
        return out
    }

    private fun showPopup(text: String) {
        popup.text = text
        popup.visibility = View.VISIBLE
        popupJob?.cancel()
        popupJob = activity.lifecycleScope.launch {
            delay(POPUP_MS)
            popup.visibility = View.GONE
        }
    }

    private fun loadQuickChat() {
        quickLoaded = true
        activity.lifecycleScope.launch {
            val fromLauncher = withContext(Dispatchers.IO) {
                runCatching { BrawlSetupNative.quickChat() }.getOrDefault("")
            }.lines().map { it.trim() }.filter { it.isNotEmpty() }
            quick.removeAllViews()
            for (text in fromLauncher.ifEmpty { DEFAULT_QUICK_CHAT }) {
                val chip = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
                chip.text = text
                chip.isAllCaps = false
                chip.minHeight = dp(40)
                chip.minimumHeight = dp(40)
                chip.insetTop = 0
                chip.insetBottom = 0
                chip.setOnClickListener { send(text) }
                quick.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(6)
                })
            }
        }
    }

    private fun send(text: String) {
        if (text.isBlank()) return
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { BrawlSetupNative.chatSend(text) }.getOrDefault("")
            }
            val problem = when (result) {
                "sent" -> null
                "too-fast" -> "Slow down: at most 5 messages in 5 seconds."
                "no-readers" -> "The other player's chat isn't connected yet. Try again in a moment."
                "no-group" -> "Chat opens in a room or a match."
                "empty" -> null
                else -> "Could not send."
            }
            if (result == "sent" || result == "empty") input.text.clear()
            hint.text = problem ?: ""
            hint.visibility = if (problem == null) View.GONE else View.VISIBLE
            serial = 0  // show the sent line at once
        }
    }

    fun openPanel() {
        if (!active) return
        panel.visibility = View.VISIBLE
        popup.visibility = View.GONE
        unread = 0
        button.text = activity.getString(R.string.netplay_chat_label)
        serial = 0  // redraw everything now
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** True when the panel was open (Back closes it instead of opening the menu). */
    fun closePanel(): Boolean {
        if (panel.visibility != View.VISIBLE) return false
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(input.windowToken, 0)
        input.clearFocus()
        hint.visibility = View.GONE
        panel.visibility = View.GONE
        return true
    }

    companion object {
        private const val POLL_MS = 250L
        private const val POPUP_MS = 4000L
        // Members' colors by joining order (Online::Chat Member.color 0-3), readable on both themes.
        private val COLORS = intArrayOf(
            Color.rgb(0x4F, 0x9D, 0xFF), Color.rgb(0xFF, 0x6B, 0x6B), Color.rgb(0x4C, 0xC3, 0x6B), Color.rgb(0xE8, 0xA8, 0x38),
        )
        // When the launcher's quick-chat.json is not on the phone.
        private val DEFAULT_QUICK_CHAT = listOf(
            "GG", "Good luck, have fun!", "One more?", "Nice!", "Thanks for the games!", "Lag on my end, sorry", "brb",
        )
    }
}
