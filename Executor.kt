package com.example.mobileexecutor

/*
 * MobileExecutor.kt — floating script console for Android games.
 *
 * A small draggable bubble floats over your game. Tap it to open a full
 * script editor console; tap the _ button to collapse it back to the bubble.
 * Scripts are delivered to your game through ScriptBridge.
 *
 * ── Setup ──────────────────────────────────────────────────────────────
 * 1. AndroidManifest.xml, inside <application>:
 *      <activity android:name=".MainActivity" android:exported="true">
 *          <intent-filter>
 *              <action android:name="android.intent.action.MAIN" />
 *              <category android:name="android.intent.category.LAUNCHER" />
 *          </intent-filter>
 *      </activity>
 *      <service android:name=".FloatingExecutorService"
 *               android:exported="false"
 *               android:foregroundServiceType="specialUse" />
 *
 * 2. AndroidManifest.xml, permissions:
 *      <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" />
 *      <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
 *      <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
 *      <uses-permission android:name="android.permission.INTERNET" />   <!-- only for TCP bridge -->
 *
 * 3. In your game's Activity (same app), receive scripts:
 *      ScriptBridge.hooks = object : ScriptBridge.GameHooks {
 *          override fun onScript(code: String) {
 *              runOnUiThread { myGameEngine.execute(code) }
 *          }
 *      }
 *
 * 4. Launch MainActivity once, grant the overlay permission, tap START.
 *    The bubble now lives over your game until you tap the X (exit) button.
 *
 * ── Customizing the GUI ────────────────────────────────────────────────
 * Change ExecutorTheme fields (below) before starting the service, or
 * call ExecutorTheme.apply(...) at runtime to restyle live.
 *
 * ── Bridge modes ───────────────────────────────────────────────────────
 *  * SAME APP (default): ScriptBridge.hooks — direct in-memory call.
 *  * SEPARATE APPS: set ScriptBridge.tcpPort (e.g. 17891) and run the
 *    tiny TcpScriptServer in your game app; the console sends each script
 *    as one UTF-8 line to 127.0.0.1:<port>.
 */

import android.app.*
import android.content.*
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.method.ScrollingMovementMethod
import android.view.*
import android.view.WindowManager
import android.widget.*
import androidx.core.app.NotificationCompat
import java.io.OutputStreamWriter
import java.net.Socket
import kotlin.math.abs

// ═══════════════════════ THEME (customize freely) ═══════════════════════

object ExecutorTheme {
    var accent   = Color.parseColor("#89b4fa")   // run button, bubble icon
    var bg       = Color.parseColor("#CC1e1e2e") // panel background (CC = 80% opacity)
    var fg       = Color.parseColor("#FFcdd6f4") // text
    var consoleFg= Color.parseColor("#FFa6e3a1") // output text
    var buttonBg = Color.parseColor("#FF313244")
    var bubbleBg = Color.parseColor("#E6313244")
    var editorBg = Color.parseColor("#FF11111b")
    var font     = Typeface.MONOSPACE
    var bubbleText = "▶"

    fun rounded(color: Int, radiusDp: Float, ctx: android.content.Context): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(color)
        d.cornerRadius = radiusDp * ctx.resources.displayMetrics.density
        return d
    }
}

// ═══════════════════════ SCRIPT BRIDGE ══════════════════════════════════

object ScriptBridge {
    interface GameHooks { fun onScript(code: String) }

    /** Set this in your game (same app). */
    @Volatile var hooks: GameHooks? = null

    /** If > 0, scripts are ALSO sent over TCP localhost to your game. */
    @Volatile var tcpPort: Int = 0

    @Volatile private var sock: Socket? = null

    fun send(code: String) {
        hooks?.onScript(code)
        if (tcpPort > 0) Thread {
            try {
                val s = sock ?: Socket("127.0.0.1", tcpPort).also { sock = it }
                val w = OutputStreamWriter(s.getOutputStream())
                w.write(code.replace("\n", " ") + "\n"); w.flush()
            } catch (e: Exception) { try { sock?.close() } catch (_: Exception) {}; sock = null }
        }.start()
    }
}

/** Tiny server: run inside your game app if the console lives in a separate APK. */
class TcpScriptServer(val port: Int, val onScript: (String) -> Unit) {
    @Volatile var running = true
    fun start() = Thread {
        val server = java.net.ServerSocket(port)
        while (running) {
            try {
                val s = server.accept()
                Thread {
                    s.inputStream.bufferedReader().forEachLine { line ->
                        if (line.isNotBlank()) onScript(line)
                    }
                }.start()
            } catch (_: Exception) {}
        }
    }.also { it.isDaemon = true; it.start() }
}

// ═══════════════════════ ENTRY ACTIVITY ═════════════════════════════════

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 80, 40, 40)
            setBackgroundColor(Color.WHITE)
        }
        val label = TextView(this).apply {
            text = "Mobile Script Executor"
            textSize = 22f; setTextColor(Color.BLACK)
        }
        val btn = Button(this).apply {
            text = "START CONSOLE"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")))
                } else {
                    ContextCompat_startService()
                    finish()
                }
            }
        }
        layout.addView(label); layout.addView(btn)
        setContentView(layout)
    }

    private fun ContextCompat_startService() {
        val i = Intent(this, FloatingExecutorService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }
}

// ═══════════════════════ FLOATING CONSOLE SERVICE ═══════════════════════

class FloatingExecutorService : Service() {

    private lateinit var wm: WindowManager
    private var bubble: View? = null
    private var panel: View? = null
    private var lastX = 0; private var lastY = 0
    private var touchX = 0f; private var touchY = 0f

    private val overlayType: Int
        get() = if (Build.VERSION.SDK_INT >= 26)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        startForeground(1, buildNotification())
        showBubble()
    }

    private fun buildNotification(): Notification {
        val ch = NotificationChannel("exec", "Executor", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        val pi = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, "exec")
            .setContentTitle("Script console active")
            .setContentText("Tap the bubble to open")
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentIntent(pi)
            .build()
    }

    // ---------- bubble (collapsed) ----------

    private fun showBubble() {
        if (bubble != null) return
        val tv = TextView(this).apply {
            text = ExecutorTheme.bubbleText
            textSize = 22f; setTextColor(ExecutorTheme.accent)
            typeface = ExecutorTheme.font
            gravity = Gravity.CENTER
            background = ExecutorTheme.rounded(ExecutorTheme.bubbleBg, 28f, this@FloatingExecutorService)
            setOnTouchListener(dragTouch { openPanel() })
        }
        val params = WindowManager.LayoutParams(
            dp(56), dp(56), overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = dp(16); y = dp(120) }
        bubble = tv
        wm.addView(tv, params)
    }

    // ---------- panel (expanded console) ----------

    private fun openPanel() {
        if (panel != null) return
        val pad = dp(10)

        // title bar: drag handle  |  _ minimize   X exit
        val title = TextView(this).apply {
            text = "⌘ Script Console"; textSize = 15f
            setTextColor(ExecutorTheme.fg); typeface = ExecutorTheme.font
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val minimize = miniButton("—") { closePanel() }
        val exit = miniButton("✕") { stopSelf() }
        val titleBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            addView(minimize); addView(exit)
        }

        // editor
        val editor = EditText(this).apply {
            setTextColor(ExecutorTheme.fg); setHintTextColor(ExecutorTheme.fg and 0x80FFFFFF.toInt())
            setBackgroundColor(ExecutorTheme.editorBg)
            typeface = ExecutorTheme.font; textSize = 13f
            gravity = Gravity.TOP or Gravity.START
            hint = "-- enter script\ntp(100, 200)\nspawn_enemy(\"goblin\")"
            minLines = 6
            setPadding(pad, pad, pad, pad)
        }

        // output console
        val console = TextView(this).apply {
            setTextColor(ExecutorTheme.consoleFg); typeface = ExecutorTheme.font; textSize = 12f
            setBackgroundColor(ExecutorTheme.editorBg)
            movementMethod = ScrollingMovementMethod()
            setPadding(pad, pad, pad, pad)
        }
        fun log(msg: String) {
            console.append(msg + "\n")
            val layout = console.layout ?: return
            val scroll = layout.getLineTop(console.lineCount) - console.height
            if (scroll > 0) console.scrollTo(0, scroll)
        }

        // buttons
        val run = bigButton("▶ RUN", ExecutorTheme.accent) {
            val code = editor.text.toString()
            log("» " + code.trim().lines().firstOrNull())
            try { ScriptBridge.send(code); log("[sent to game]") }
            catch (e: Exception) { log("[error] ${e.message}") }
        }
        val clear = bigButton("CLEAR") { console.text = "" }
        val loadSample = bigButton("SAMPLE") {
            editor.setText("god_mode(true)\ntp(50, 10)\ngive_item(\"sword\", 1)")
        }

        val panelView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ExecutorTheme.rounded(ExecutorTheme.bg, 16f, this@FloatingExecutorService)
            addView(titleBar)
            addView(editor, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(console, LinearLayout.LayoutParams(-1, dp(110)))
            addView(LinearLayout(this@FloatingExecutorService).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(pad, pad, pad, pad)
                addView(run); addView(clear); addView(loadSample)
            })
            setOnTouchListener(dragTouch {}) // whole panel draggable via title area
        }

        val params = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(), -2,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }
        panel = panelView
        wm.addView(panelView, params)
    }

    private fun closePanel() {
        panel?.let { wm.removeView(it) }; panel = null
    }

    override fun onDestroy() {
        closePanel()
        bubble?.let { wm.removeView(it) }; bubble = null
        super.onDestroy()
    }

    // ---------- helpers ----------

    private fun miniButton(label: String, onTap: () -> Unit) = TextView(this).apply {
        text = label; textSize = 16f; setTextColor(ExecutorTheme.fg)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = ExecutorTheme.rounded(ExecutorTheme.buttonBg, 12f, this@FloatingExecutorService)
        setOnClickListener { onTap() }
    }

    private fun bigButton(label: String, color: Int = ExecutorTheme.buttonBg,
                          onTap: () -> Unit) = Button(this).apply {
        text = label; setTextColor(Color.WHITE)
        setBackgroundColor(color)
        setOnClickListener { onTap() }
        layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginEnd = dp(6)
        }
    }

    /** Drag-to-move touch listener; fires `onTap` when the gesture wasn't a drag. */
    private fun dragTouch(onTap: () -> Unit) = View.OnTouchListener { v, event ->
        val params = v.layoutParams as WindowManager.LayoutParams
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                lastX = params.x; lastY = params.y
                touchX = event.rawX; touchY = event.rawY
                false
            }
            MotionEvent.ACTION_MOVE -> {
                params.x = lastX + (event.rawX - touchX).toInt()
                params.y = lastY + (event.rawY - touchY).toInt()
                wm.updateViewLayout(v, params)
                true
            }
            MotionEvent.ACTION_UP -> {
                val moved = abs(event.rawX - touchX) + abs(event.rawY - touchY) > 24
                if (!moved) onTap()
                true
            }
            else -> false
        }
    }

    private fun dp(v: Int) =
        (v * resources.displayMetrics.density).toInt()
}
