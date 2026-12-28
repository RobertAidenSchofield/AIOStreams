package io.github.viren070.aiostreams.iptv

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Xml
import java.io.InputStream
import java.net.*
import java.security.KeyStore
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal data class Source(val m3u: String, val xml: String, val limit: Int)
internal data class Row(val key: Long, val label: String, val fav: Boolean)
internal data class Game(val label: String, val start: Long, val teams: List<List<String>>)

internal class DeviceStore(private val context: Context) {
    private val db by lazy {
        SQLiteDatabase.openOrCreateDatabase(context.noBackupFilesDir.resolve("device-tv.db"),null).apply {
            execSQL("CREATE TABLE IF NOT EXISTS source(m BLOB,x BLOB,lim INTEGER,updated INTEGER)")
            execSQL("CREATE TABLE IF NOT EXISTS channels(id TEXT,name TEXT,grp TEXT,url BLOB,fav INTEGER)")
            execSQL("CREATE TABLE IF NOT EXISTS guide(id TEXT,a INTEGER,b INTEGER,title TEXT)")
            execSQL("CREATE INDEX IF NOT EXISTS timeline ON guide(id,a)")
        }
    }
    private val key by lazy {
        val alias = "device-tv-v1"
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.getKey(alias,null) as? SecretKey ?: KeyGenerator.getInstance("AES","AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build())
            generateKey()
        }
    }
    private fun seal(value: String) = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE,key)
        iv + doFinal(value.toByteArray())
    }
    private fun open(bytes: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,bytes,0,12))
        String(doFinal(bytes,12,bytes.size-12), Charsets.UTF_8)
    }
    fun source() = db.rawQuery("SELECT * FROM source",null).use {
        if (it.moveToFirst()) Source(open(it.getBlob(0)),open(it.getBlob(1)),it.getInt(2)) else null
    }
    fun due() = db.rawQuery("SELECT updated FROM source",null).use {
        it.moveToFirst() && System.currentTimeMillis()-it.getLong(0) >= 21600000L
    }
    private fun read(uri: String, consume: (InputStream,String) -> Unit) {
        if (uri.startsWith("content://")) {
            context.contentResolver.openInputStream(Uri.parse(uri))!!.use { consume(it,uri) }
            return
        }
        require(web(uri))
        val conn = URI(uri).toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            conn.connectTimeout = 10000
            conn.readTimeout = 20000
            conn.useCaches = false
            require(conn.responseCode == 200)
            conn.inputStream.use { consume(it,conn.url.toString()) }
        } finally { conn.disconnect() }
    }
    private fun transaction(block: () -> Unit) {
        db.beginTransaction()
        try { block(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }
    fun clear() = transaction {
        for (table in listOf("guide","channels","source")) db.delete(table,null,null)
    }
    fun update(s: Source) {
        val fav = mutableSetOf<Pair<String,String>>()
        if (source()?.m3u == s.m3u) db.rawQuery("SELECT id,name FROM channels WHERE fav=1",null).use {
            while (it.moveToNext()) fav.add(it.getString(0) to it.getString(1))
        }
        transaction {
            for (table in listOf("guide","channels","source")) db.delete(table,null,null)
            val ids = hashSetOf<String>()
            read(s.m3u) { stream, base ->
                playlist(stream,base) {
                    if (it.id.isNotBlank()) ids.add(it.id)
                    db.execSQL("INSERT INTO channels VALUES(?,?,?,?,?)",arrayOf(it.id,it.name,it.group,seal(it.url),
                        if ((it.id to it.name) in fav) 1 else 0))
                }
            }
            if (s.xml.isNotBlank()) read(s.xml) { stream,_ ->
                guide(Xml.newPullParser(),stream,System.currentTimeMillis()) {
                    if (it.id in ids) db.execSQL("INSERT INTO guide VALUES(?,?,?,?)",arrayOf<Any>(it.id,it.start,it.end,it.title))
                }
            }
            db.execSQL("INSERT INTO source VALUES(?,?,?,?)",arrayOf(seal(s.m3u),seal(s.xml),s.limit,System.currentTimeMillis()))
        }
    }
    fun favorite(row: Row) = db.execSQL("UPDATE channels SET fav=1-fav WHERE rowid=?",arrayOf(row.key))
    fun url(row: Row) = db.rawQuery("SELECT url FROM channels WHERE rowid=?",arrayOf(row.key.toString())).use {
        check(it.moveToFirst()); open(it.getBlob(0)).also { value -> require(web(value)) }
    }
    fun rows(query: String, favorites: Boolean, game: Game?, offset: Int): List<Row> {
        val now = System.currentTimeMillis()
        val hits = hashSetOf<String>()
        if (game != null) db.rawQuery("SELECT id,title FROM guide WHERE a BETWEEN ? AND ?",
            arrayOf((game.start-7200000).toString(),(game.start+7200000).toString())).use {
            while (it.moveToNext()) if (matches(it.getString(1),game.teams)) hits.add(it.getString(0))
        }
        val rows = mutableListOf<Row>()
        var skipped = 0
        db.rawQuery("SELECT rowid,id,name,grp,fav FROM channels WHERE (?='0' OR fav=1) AND (name LIKE ? OR grp LIKE ?)",
            arrayOf(if(favorites) "1" else "0","%$query%","%$query%")).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(1)
                if (game != null && id !in hits) continue
                if (skipped++ < offset) continue
                if (rows.size == 201) break
                val fav = c.getInt(4)==1
                var label = (if (fav) "★  " else "")+c.getString(2)+"   "+c.getString(3)
                if (id.isNotEmpty()) db.rawQuery(
                    "SELECT a,title FROM guide WHERE id=? AND b>? ORDER BY a LIMIT 2",arrayOf(id,now.toString())).use {
                    while (it.moveToNext()) label += "\n"+(if(it.getLong(0)<=now) "Now" else
                        android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(it.getLong(0))))+"   "+it.getString(1)
                }
                rows.add(Row(c.getLong(0),label,fav))
            }
        }
        return rows
    }
    fun games(path: String): List<Game> {
        val result = mutableListOf<Game>()
        read("https://site.api.espn.com/apis/site/v2/sports/$path/scoreboard") { stream,_ ->
            val events = JSONObject(decoded(stream,4194304).bufferedReader().readText()).getJSONArray("events")
            for (i in 0 until events.length()) {
                val e = events.getJSONObject(i)
                val sides = e.getJSONArray("competitions").getJSONObject(0).getJSONArray("competitors")
                if (sides.length()!=2) continue
                val teams = (0..1).map { j ->
                    val team = sides.getJSONObject(j).getJSONObject("team")
                    listOf("displayName","name","abbreviation","shortDisplayName").map { team.optString(it) }
                }
                val label = (0..1).joinToString("   •   ") { j -> teams[j][0]+" "+sides.getJSONObject(j).optString("score") }
                result.add(Game(label+"   "+e.getJSONObject("status").getJSONObject("type").optString("shortDetail"),
                    java.time.OffsetDateTime.parse(e.getString("date")).toInstant().toEpochMilli(),teams))
            }
        }
        return result
    }
    fun close() = db.close()
}
