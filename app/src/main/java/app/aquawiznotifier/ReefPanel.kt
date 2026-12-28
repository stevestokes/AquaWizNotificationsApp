package app.aquawiznotifier

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.*
import org.json.JSONObject
import java.time.Instant
import kotlin.concurrent.thread

internal class ReefPanel(private val host: Activity, private val store: SecureStore) {
    private val prefs = host.getSharedPreferences("reef_options", 0)
    private val handler = Handler(Looper.getMainLooper())
    private var foreground = false
    private var home = false
    private var busy = false
    private var generation = 0
    private fun label(text: String, size: Float, bold: Boolean=false) = AwUi.label(host,text,size,bold)
    private fun toggle(key: String, title: String) = CheckBox(host).apply {
        text = title
        setTextColor(AwUi.INK)
        isChecked = prefs.getBoolean(key,false)
        setOnCheckedChangeListener { _, enabled ->
            prefs.edit().putBoolean(key,enabled).apply()
            reset()
        }
    }
    private val apex = toggle("apex","Show Neptune Apex on Home")
    private val cloud = toggle("supabase","Enable Supabase connection")
    private val state = label("",13f)
    private val age = label("",12f)
    private val metrics = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
    private val heading = label("Neptune Apex",17f,true)
    private val fold = label("",14f,true)
    private val cells = mutableListOf<TextView>()
    private fun addMetrics(vararg names: String) {
        val line=LinearLayout(host)
        for (name in names) {
            val cell=LinearLayout(host).apply {
                orientation=LinearLayout.VERTICAL
                setPadding(0,AwUi.dp(host,10),0,0)
                addView(label(name,12f))
                val number = label("—",19f,true)
                cells.add(number)
                addView(number)
            }
            line.addView(cell,LinearLayout.LayoutParams(0,-2,1f))
        }
        metrics.addView(line)
    }
    private fun TextView.showValue(value: String) {
        if (text.toString()!=value) text=value
    }
    private var collapsed = prefs.getBoolean("compact_card",false)
    private var hasData = false
    private var ph: String? = null

    private fun updateCard() {
        metrics.visibility = if (collapsed || !hasData) View.GONE else View.VISIBLE
        heading.showValue(if (collapsed && ph!=null) "Neptune Apex · pH $ph" else "Neptune Apex")
        fold.showValue(if (collapsed) "Expand  ⌄" else "Collapse  ⌃")
        fold.setTextColor(AwUi.BLUE)
    }
    val card = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        background = AwUi.surface(host)
        val p = AwUi.dp(host,16)
        setPadding(p,p/2,p,p/2)
        visibility = View.GONE
        addView(LinearLayout(host).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = AwUi.dp(host,48)
            val titles = LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                addView(heading)
                addView(age)
            }
            addView(titles,LinearLayout.LayoutParams(0,-2,1f))
            addView(fold)
            setOnClickListener {
                collapsed = !collapsed
                prefs.edit().putBoolean("compact_card",collapsed).apply()
                updateCard()
            }
        })
        addMetrics("Alk · dKH","Ca · ppm","Mg · ppm")
        addMetrics("Display pH","Reactor pH","DT · °F")
        addMetrics("Salt probe","ORP · mV","Temp · °F")
        addView(metrics)
        updateCard()
    }
    private fun field(title: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(host).apply {
        hint = title
        contentDescription = title
        setSingleLine()
        isSaveEnabled = false
        inputType = type
        setTextColor(AwUi.INK)
        setHintTextColor(AwUi.MUTED)
        textSize = 14f
    }
    private val ref = field("Project reference (20 characters)")
    private val key = field("Publishable key (sb_publishable_…)")
    private val email = field("Reader email",InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
    private val password = field("Reader password",InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
    private val connect = AwUi.button(host,"Connect reader",true)
    private val forget = AwUi.button(host,"Forget connection")
    private val editor = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        addView(label("Use your own AquaWiz Supabase project and a read-only account. Never enter the NAS password or a secret key.",13f))
        listOf(ref,key,email,password,connect).forEach { addView(it,AwUi.stacked(host)) }
    }
    fun configure(box: LinearLayout) {
        box.addView(AwUi.label(host,"Neptune Apex",14f,true),AwUi.stacked(host))
        listOf(apex,cloud,state,editor,forget).forEach { box.addView(it,AwUi.stacked(host)) }
        forget.setOnClickListener {
            store.saveReefSession(null)
            listOf(ref,key,email,password).forEach { it.text.clear() }
            reset()
        }
        connect.setOnClickListener {
            val project = try { ReefProject(ref.text.toString().trim(),key.text.toString().trim()) }
                catch(e: IllegalArgumentException) { state.text=e.message; return@setOnClickListener }
            val user = email.text.toString().trim()
            val secret = password.text.toString()
            if (user.isBlank() || secret.isEmpty()) { state.text="Enter your reader login."; return@setOnClickListener }
            password.text.clear()
            state.text="Checking reader access…"
            val api=ReefCloud(project)
            request({
                val session=api.signIn(user,secret)
                api.checkReader(session.getString("access"))
                session
            }, { session ->
                store.saveReefSession(session.toString())
                reset()
            }, { state.text=it })
        }
        reset()
    }
    private var notificationOptions: View? = null

    fun notificationOptions(box: LinearLayout) {
        val fields = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        fields.addView(label("Trident · add to KH alerts",14f,true))
        fields.addView(label("All available values are saved in History. Choose which to show in expanded notifications.",12f),AwUi.stacked(host))
        for (series in ChartSeries.values().filter { it.trident }) {
            fields.addView(CheckBox(host).apply {
                text = when(series) {
                    ChartSeries.TRIDENT_ALK -> "Alkalinity · dKH"
                    ChartSeries.TRIDENT_CA -> "Calcium · ppm"
                    else -> "Magnesium · ppm"
                }
                setTextColor(AwUi.INK)
                val key = "notify_" + series.name
                isChecked = prefs.getBoolean(key,false)
                setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean(key,checked).apply() }
            })
        }
        notificationOptions = fields
        fields.visibility = if (apex.isChecked) View.VISIBLE else View.GONE
        box.addView(fields,AwUi.stacked(host,AwUi.SECTION_GAP))
    }

    private fun reset() {
        notificationOptions?.visibility = if (apex.isChecked) View.VISIBLE else View.GONE
        generation++
        handler.removeCallbacks(tick)
        hasData=false
        password.text.clear()
        val saved = store.reefSession()!=null
        editor.visibility=if(cloud.isChecked && !saved) View.VISIBLE else View.GONE
        forget.visibility=if(saved) View.VISIBLE else View.GONE
        card.visibility=if(apex.isChecked && cloud.isChecked && saved) View.VISIBLE else View.GONE
        state.text=when {
            !cloud.isChecked && apex.isChecked -> "Enable Supabase to receive Apex readings from your collector."
            !cloud.isChecked -> "Optional · No cloud requests"
            !saved -> "Connect a reader account."
            !apex.isChecked -> "Reader saved · Apex is off"
            else -> "Reader saved · Refreshes every minute on Home"
        }
        age.text="Waiting for readings…"
        ph=null; updateCard()
        schedule()
    }
    fun resume() { if (!foreground) { foreground=true; schedule() } }
    fun pause() { foreground=false; handler.removeCallbacks(tick) }
    fun section(isHome: Boolean) { if (home!=isHome) { home=isHome; schedule() } }
    private val tick=Runnable { poll() }
    private fun active() = foreground && home && card.visibility==View.VISIBLE
    private fun schedule(delay: Long=0L) {
        handler.removeCallbacks(tick)
        if(active() && !busy) handler.postDelayed(tick,delay)
    }
    private fun <T> request(work:()->T,success:(T)->Unit,failure:(String)->Unit) {
        if(busy) return
        val version=generation
        busy=true
        connect.isEnabled=false
        thread(name="reef-reader") {
            val result=runCatching(work)
            handler.post {
                if(host.isDestroyed || host.isFinishing) return@post
                busy=false
                connect.isEnabled=true
                if(version!=generation) { schedule(); return@post }
                try {
                    result.fold(success) { failure(if(it is ReefError) it.message.orEmpty() else "Connection failed. Check network and project settings.") }
                } catch(_: Exception) { failure("Could not save session. Reconnect in Config.") }
                schedule(60_000L)
            }
        }
    }
    private fun poll() {
        if(!active()) return
        request({ ReefReader.read(store) }, { s ->
            hasData=true
            age.showValue("Snapshot · "+s.age(Instant.now()))
            ph=s.displayPh()?.let { "%.2f".format(it) }
            updateCard()
            val readings = listOf(s.value("9_0",2),s.value("9_1"),s.value("9_2"),
                s.value("base_pH",2),s.value("base_pH2",2),s.value("6_0",1),
                s.value("base_Cond",1),s.value("6_2"),s.value("base_Temp",1))
            cells.forEachIndexed { index, cell -> cell.showValue(readings[index]) }
        }, { hasData=false; ph=null; updateCard(); age.showValue(it) })
    }
}
