package io.github.viren070.aiostreams.iptv

import android.app.*
import android.content.Intent
import android.graphics.Color
import android.os.*
import android.view.*
import android.widget.*
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.ui.PlayerView
import com.robertschofield.onda.engine.*
import io.github.viren070.aiostreams.MainActivity
import java.util.concurrent.Executors

/** Only the explicit library button starts the server-backed WebView. */
class DeviceTvActivity : Activity() {
    private val store by lazy { DeviceStore(applicationContext) }
    private val worker = Executors.newSingleThreadExecutor()
    private val sessions = mutableListOf<OndaPlayer>()
    private val selected = mutableListOf<Row>()
    private var screen = "home"
    private var epoch = 0
    private var active = false
    private var limit = 1
    private var favorites = false
    private var offset = 0
    private var query = ""
    private var game: Game? = null
    private var playlist = ""
    private var xml = ""
    private lateinit var root: LinearLayout

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        home()
    }
    private fun page(id: String, title: String) {
        epoch++
        screen = id
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(8,14,25))
            setPadding(28,18,28,18)
        }
        setContentView(root)
        if (title.isNotEmpty()) root.addView(TextView(this).apply {
            text = title
            textSize = 21f
            setTextColor(Color.rgb(112,190,255))
            setPadding(8,6,8,12)
        })
    }
    private fun button(label: String, click: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { click() }
    }
    private fun actions(vararg buttons: Button) {
        root.addView(LinearLayout(this).apply {
            buttons.forEach { addView(it,LinearLayout.LayoutParams(0,-2,1f)) }
        })
    }
    private fun list(labels: List<String>, click: (Int)->Unit) {
        root.addView(ListView(this).apply {
            adapter = ArrayAdapter<String>(this@DeviceTvActivity,android.R.layout.simple_list_item_1,labels)
            setOnItemClickListener { _,_,i,_ -> click(i) }
            emptyView = null
        },LinearLayout.LayoutParams(-1,0,1f))
        if (labels.isEmpty()) root.addView(button("No results · Back") { back() })
    }
    private fun <T> load(job: ()->T, done: (T)->Unit) {
        val token = ++epoch
        worker.execute {
            val r = runCatching(job)
            runOnUiThread {
                if (token == epoch && !isDestroyed && !isFinishing) r.fold(done) {
                    page("error","Could not complete request")
                    root.addView(button("Check network, files or source URLs · Back") { home() })
                }
            }
        }
    }
    private fun home() {
        page("home","ONDA     /     Choose a library")
        selected.clear()
        game = null
        query = ""
        favorites = false
        root.addView(button("Device IPTV   ·   Local channels and guide") {
            page("loading","Opening local guide…")
            load({
                store.source()?.also {
                    if (store.due() && runCatching { store.update(it) }.isFailure)
                        runOnUiThread { Toast.makeText(this,"Refresh failed. Using saved channels.",Toast.LENGTH_LONG).show() }
                }
            }) { s -> if (s == null) setup() else { limit = s.limit; channels() } }
        })
        root.addView(button("IPTV sources   ·   Add, replace or remove") { setup() })
        root.addView(button("AIOStreams   ·   Server library") {
            startActivity(Intent(this,MainActivity::class.java))
        })
    }
    private fun setup() {
        page("setup","Device IPTV    /    One local playlist and optional XMLTV")
        val m = EditText(this)
        val x = EditText(this)
        val cap = Spinner(this)
        cap.adapter = ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,
            (1..maximum()).map { "$it simultaneous stream(s)" })
        cap.setSelection(limit.coerceAtMost(maximum())-1)
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(form) })
        for ((i,field) in listOf(m,x).withIndex()) {
            field.apply {
                hint = if(i==0) "M3U URL" else "XMLTV URL (optional)"
                setSingleLine()
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText(if(i==0) playlist else xml)
            }
            form.addView(field)
            form.addView(button(if(i==0) "Choose playlist file" else "Choose XML or XML.GZ file") {
                playlist=m.text.toString()
                xml=x.text.toString()
                try {
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                        .addCategory(Intent.CATEGORY_OPENABLE),100+i)
                } catch (_: android.content.ActivityNotFoundException) {
                    Toast.makeText(this,"No file picker installed. Use a URL.",Toast.LENGTH_SHORT).show()
                }
            })
        }
        form.addView(cap)
        form.addView(button("Import and replace saved lineup") {
            val source = Source(m.text.toString().trim(),x.text.toString().trim(),cap.selectedItemPosition+1)
            if (source.m3u.isEmpty()) return@button
            AlertDialog.Builder(this).setMessage("Replace the saved lineup on this device? Use HTTPS where available. HTTP exposes credentials in transit.")
                .setPositiveButton("Import") { _,_ -> refresh(source) }.setNegativeButton("Cancel",null).show()
        })
        form.addView(button("Refresh saved sources") { refresh(null) })
        form.addView(button("Remove saved IPTV data") {
            AlertDialog.Builder(this).setMessage("Remove the local playlist, guide and favourites?")
                .setPositiveButton("Remove") { _,_ ->
                    load({ store.clear() }) { playlist=""; xml=""; home() }
                }.setNegativeButton("Cancel",null).show()
        })
    }
    override fun onActivityResult(code: Int,result: Int,data: Intent?) {
        super.onActivityResult(code,result,data)
        if (result!=RESULT_OK || code !in 100..101) return
        val uri = data?.data ?: return
        if (uri.scheme!="content") return
        runCatching { contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        if (code==100) playlist=uri.toString() else xml=uri.toString()
        setup()
    }
    private fun refresh(source: Source?) {
        page("loading","Importing on this device…")
        selected.clear()
        load({ (source ?: requireNotNull(store.source())).also { store.update(it) } }) {
            limit=it.limit
            playlist=""; xml=""; query=""; game=null; favorites=false
            channels()
        }
    }
    private fun maximum() = if (!Process.is64Bit() || getSystemService(ActivityManager::class.java)?.isLowRamDevice == true) 2 else 4
    private fun channels(start: Int = 0) {
        offset=start
        page("channels",game?.label ?: "ONDA    /    Device IPTV     ·     Now and next")
        actions(button("All") { favorites=false; query=""; game=null; channels() },
            button("★ Saved") { favorites=true; game=null; query=""; channels() },
            button("Search") {
                val input = EditText(this).apply { hint="Channel or group"; setText(query) }
                AlertDialog.Builder(this).setView(input).setPositiveButton("Search") { _,_ ->
                    query=input.text.toString(); game=null; channels()
                }.show()
            },button("Scores") { leagues() },button("Multiview ${selected.size}/$limit") { choices() })
        val q=query
        val f=favorites
        val match=game
        load({ store.rows(q,f,match,start) }) { rows ->
            if (start>0 || rows.size>200) {
                actions(button("Previous") { channels((start-200).coerceAtLeast(0)) }.apply { isEnabled=start>0 },
                    button("Next") { channels(start+200) }.apply { isEnabled=rows.size>200 })
            }
            list(rows.take(200).map { it.label }) { i ->
                val row=rows[i]
                val remove = selected.any { it.key==row.key }
                AlertDialog.Builder(this).setTitle(row.label.substringBefore('\n'))
                    .setItems(arrayOf("Watch live",if(row.fav) "Remove favourite" else "Save favourite",
                        if(remove) "Remove from multiview" else "Add to multiview")) { _,action ->
                        when(action) {
                            0 -> play(listOf(row))
                            1 -> load({store.favorite(row)}) { channels(if(favorites && rows.size==1) 0 else offset) }
                            2 -> {
                                if(remove) selected.removeAll { it.key==row.key }
                                else if(selected.size<limit.coerceAtMost(maximum())) selected.add(row)
                                else Toast.makeText(this,"Stream limit reached. Check IPTV sources.",Toast.LENGTH_LONG).show()
                                channels(offset)
                            }
                        }
                    }.show()
            }
        }
    }
    private fun choices() {
        val names = listOf("Start multiview","Clear selection")+selected.map { "Remove "+it.label.substringBefore('\n') }
        AlertDialog.Builder(this).setItems(names.toTypedArray()) { _,i ->
            when(i) {
                0 -> if(selected.isNotEmpty()) play(selected.toList()) else Toast.makeText(this,"Add channels first",Toast.LENGTH_SHORT).show()
                1 -> { selected.clear(); channels() }
                else -> { selected.removeAt(i-2); channels() }
            }
        }.show()
    }
    private fun leagues() {
        page("scores","Match scores   /   ESPN")
        val leagues = linkedMapOf("NFL" to "football/nfl","NBA" to "basketball/nba","MLB" to "baseball/mlb",
            "NHL" to "hockey/nhl","WNBA" to "basketball/wnba","MLS" to "soccer/usa.1",
            "Premier League" to "soccer/eng.1","LaLiga" to "soccer/esp.1",
            "Champions League" to "soccer/uefa.champions","College Football" to "football/college-football")
        list(leagues.keys.toList()) { i ->
            val path=leagues.values.elementAt(i)
            page("games","Today's scores    /    Select a game to search the local guide")
            load({store.games(path)}) { games ->
                list(games.map { it.label }) { game=games[it]; query=""; favorites=false; channels() }
            }
        }
    }
    private fun play(rows: List<Row>) {
        if (rows.size !in 1..limit.coerceAtMost(maximum())) return
        page("opening","Connecting directly…")
        load({ rows.map { store.url(it) } }) { urls ->
            if (!active) { channels(); return@load }
            page("playing","")
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            try {
                for (items in urls.withIndex().chunked(2)) {
                    val strip=LinearLayout(this)
                    root.addView(strip,LinearLayout.LayoutParams(-1,0,1f))
                    for ((i,url) in items) {
                        val tile=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
                        strip.addView(tile,LinearLayout.LayoutParams(0,-1,1f))
                        val player=OndaPlayer(this,OndaSettings(useEngine=true,standbyReconnect=false,
                            readAheadSeconds=if(urls.size>1) 8 else 15),DefaultHttpDataSource.Factory())
                        sessions.add(player)
                        player.volume=if(i==0) 1f else 0f
                        tile.addView(PlayerView(this).apply {
                            useController=false
                            isFocusable=false
                            this.player=player.player
                        },LinearLayout.LayoutParams(-1,0,1f))
                        val name=rows[i].label.substringBefore('\n')
                        val audio=button(name) {
                            sessions.forEachIndexed { j,p -> p.volume=if(j==i) 1f else 0f }
                        }
                        tile.addView(audio)
                        if (urls.size == 1) {
                            audio.setOnClickListener { audio.visibility = View.GONE; root.setOnClickListener { audio.visibility = View.VISIBLE } }
                        }
                        player.play(OndaStream(url,true))
                        val current=epoch
                        audio.post(object: Runnable {
                            override fun run() {
                                if (epoch!=current || !active) return
                                val state=player.state.value
                                val status=when {
                                    state.failure!=null -> "Unavailable"
                                    state.reconnecting -> "Reconnecting"
                                    state.onEngine -> "Onda"
                                    else -> "Media3"
                                }
                                audio.text=(if(player.volume>0) "♫ " else "")+name+"  ·  "+status
                                audio.postDelayed(this,1000)
                            }
                        })
                    }
                }
            } catch (_: Exception) {
                releasePlayers()
                page("error","Unable to start player")
                root.addView(button("Back to channels") { channels() })
            }
        }
    }
    private fun releasePlayers() {
        epoch++
        sessions.forEach { it.release() }
        sessions.clear()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private fun back() {
        when(screen) {
            "home" -> finish()
            "playing","opening" -> { releasePlayers(); channels(offset) }
            "games" -> leagues()
            "scores" -> channels()
            "channels" -> if (game!=null) { game=null; leagues() } else home()
            else -> home()
        }
    }
    @Deprecated("TV back")
    override fun onBackPressed() = back()
    override fun onStart() { super.onStart(); active=true }
    override fun onStop() {
        active=false
        if(screen=="playing" || screen=="opening") { releasePlayers(); channels(offset) }
        super.onStop()
    }
    override fun onDestroy() {
        releasePlayers()
        worker.execute { store.close() }
        worker.shutdown()
        super.onDestroy()
    }
}
