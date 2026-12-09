package com.efenzy.appels

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone as PhoneKind
import android.speech.RecognizerIntent
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {

    data class Phone(val number: String, val type: String)
    data class Contact(val key: String, val name: String, val phones: MutableList<Phone>)
    data class Call(
        val id: Long, val name: String, val subject: String,
        var contactKey: String? = null, var label: String? = null, var number: String? = null,
    )

    private companion object {
        const val REQ_SPEECH = 1
        const val REQ_PERMS = 2
        const val REQ_PICK = 3
        const val BG = "#111827"
        val COLORS = listOf(
            "#E4572E", "#D97706", "#16A34A", "#2563EB", "#9333EA",
            "#DB2777", "#0D9488", "#4F46E5", "#B45309", "#0891B2",
        )
    }

    private val prefs by lazy { getSharedPreferences("appels", MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())

    private val calls = mutableListOf<Call>()
    private var contacts = listOf<Contact>()
    private val aliases = mutableMapOf<String, MutableSet<String>>()   // nom dicté -> clés de contacts
    private val preferred = mutableMapOf<String, String>()             // clé de contact -> numéro préféré
    private var pickingFor: Call? = null

    private lateinit var list: LinearLayout
    private lateinit var countView: TextView
    private lateinit var banner: TextView
    private lateinit var undoBar: LinearLayout
    private lateinit var undoText: TextView
    private lateinit var input: EditText

    // ======================= Cycle de vie =======================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor(BG)
        window.navigationBarColor = Color.parseColor(BG)
        loadState()
        setContentView(buildUi())
        val missing = listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE).filterNot { has(it) }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMS)
    }

    override fun onResume() {
        super.onResume()
        loadContacts()   // relu à chaque retour, pour voir les contacts ajoutés entre-temps
        render()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        loadContacts()
        render()
    }

    @Deprecated("API Activity classique")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_SPEECH -> data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { add(it) }
            REQ_PICK -> pickingFor?.let { call -> data.data?.let { onPicked(call, it) } }
        }
    }

    private fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    // ======================= Répertoire =======================

    private fun loadContacts() {
        if (!has(Manifest.permission.READ_CONTACTS)) { contacts = emptyList(); return }
        val map = LinkedHashMap<String, Contact>()
        try {
            contentResolver.query(
                PhoneKind.CONTENT_URI,
                arrayOf(PhoneKind.CONTACT_ID, PhoneKind.DISPLAY_NAME_PRIMARY, PhoneKind.NUMBER, PhoneKind.TYPE, PhoneKind.LABEL),
                null, null, PhoneKind.DISPLAY_NAME_PRIMARY + " ASC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val num = c.getString(2) ?: continue
                    val type = PhoneKind.getTypeLabel(resources, c.getInt(3), c.getString(4)).toString()
                    val ct = map.getOrPut(id) { Contact(id, name, mutableListOf()) }
                    if (ct.phones.none { Match.cleanTel(it.number) == Match.cleanTel(num) }) ct.phones.add(Phone(num, type))
                }
            }
        } catch (e: Exception) {
            toast("Lecture du répertoire impossible : ${e.message}")
        }
        contacts = map.values.toList()
        // Les appels créés avant l'accès au répertoire sont rattachés s'il n'y a aucun doute.
        var changed = false
        for (call in calls) if (call.contactKey == null && call.number == null) {
            autoPick(call.name)?.let { assignContact(call, it); changed = true }
        }
        if (changed) saveState()
    }

    private fun learnedFor(key: String) = aliases.filterValues { key in it }.keys

    private fun suggest(name: String): List<Pair<Contact, Int>> =
        contacts.map { it to Match.score(name, it.name, learnedFor(it.key)) }
            .filter { it.second >= 45 }
            .sortedByDescending { it.second }
            .take(8)

    /** Contact choisi d'office seulement s'il n'y a pas d'ambiguïté. */
    private fun autoPick(name: String): Contact? {
        val s = suggest(name)
        if (s.isEmpty()) return null
        val top = s[0].second
        val second = s.getOrNull(1)?.second ?: 0
        return if ((top == 100 && second < 100) || (top >= 90 && second < 75)) s[0].first else null
    }

    private fun assignContact(call: Call, ct: Contact, number: String? = null) {
        call.contactKey = ct.key
        call.label = ct.name
        aliases.getOrPut(Match.norm(call.name)) { mutableSetOf() }.add(ct.key)
        val pref = preferred[ct.key]?.takeIf { p -> ct.phones.any { Match.cleanTel(it.number) == Match.cleanTel(p) } }
        call.number = number ?: pref ?: ct.phones.singleOrNull()?.number
        call.number?.let { preferred[ct.key] = it }
        saveState()
    }

    private fun setNumber(call: Call, ct: Contact?, number: String) {
        call.number = number
        ct?.let { preferred[it.key] = number }
        saveState()
    }

    // ======================= Actions =======================

    private fun add(text: String) {
        val p = Match.parse(text) ?: return toast("Je n’ai pas compris le nom.")
        val call = Call(System.currentTimeMillis(), p.name, p.subject)
        val auto = autoPick(p.name)
        if (auto != null) assignContact(call, auto)
        calls.add(0, call)
        saveState()
        render()
        val about = if (p.subject.isNotEmpty()) " pour ${p.subject}" else ""
        toast(
            when {
                auto != null -> "Ajouté : ${p.name}$about → ${auto.name}"
                suggest(p.name).isNotEmpty() -> "Ajouté : ${p.name}$about. Choisis le bon contact."
                else -> "Ajouté : ${p.name}$about"
            }
        )
    }

    private fun listen() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fr-FR")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Ex. : « Crée Chris pour béton »")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_SPEECH)
        } catch (e: ActivityNotFoundException) {
            toast("Aucun service de dictée trouvé. Active l’app Google, ou utilise le micro du clavier.")
        }
    }

    private fun dial(number: String) {
        val uri = Uri.parse("tel:" + number.filter { it.isDigit() || it == '+' })
        val action = if (has(Manifest.permission.CALL_PHONE)) Intent.ACTION_CALL else Intent.ACTION_DIAL
        try { startActivity(Intent(action, uri)) } catch (e: Exception) { toast("Appel impossible : ${e.message}") }
    }

    private fun onCallTap(call: Call) {
        val n = call.number
        if (n != null) dial(n) else openChooser(call)
    }

    private var lastRemoved: Pair<Int, Call>? = null
    private val hideUndo = Runnable { undoBar.visibility = View.GONE; lastRemoved = null }

    private fun remove(call: Call) {
        val i = calls.indexOf(call)
        if (i < 0) return
        calls.removeAt(i)
        saveState()
        render()
        lastRemoved = i to call
        undoText.text = "${call.name} retiré"
        undoBar.visibility = View.VISIBLE
        handler.removeCallbacks(hideUndo)
        handler.postDelayed(hideUndo, 5000)
    }

    private fun undo() {
        lastRemoved?.let { (i, c) -> calls.add(i.coerceAtMost(calls.size), c); saveState(); render() }
        hideUndo.run()
    }

    // ======================= Fenêtres de choix =======================

    private fun dialog() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)

    private fun openChooser(call: Call) {
        val cur = contacts.find { it.key == call.contactKey }
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (cur != null && cur.phones.size > 1) {
            for (p in cur.phones) {
                val mark = if (Match.cleanTel(p.number) == Match.cleanTel(call.number ?: "")) "  ✓" else ""
                items += "${cur.name} · ${p.type} · ${p.number}$mark" to { setNumber(call, cur, p.number); render() }
            }
        }
        for ((ct, _) in suggest(call.name)) {
            if (ct.key == call.contactKey) continue
            val detail = if (ct.phones.size == 1) ct.phones[0].number else "${ct.phones.size} numéros"
            items += "${ct.name} · $detail" to { chooseContact(call, ct) }
        }
        items += "🔍  Chercher un autre contact…" to { pickFromPhone(call) }
        items += "✏️  Saisir un numéro…" to { askNumber(call) }
        val title = if (cur != null || call.number != null) "Contact pour « ${call.name} »" else "Qui est ${call.name} ?"
        dialog().setTitle(title)
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun chooseContact(call: Call, ct: Contact) {
        assignContact(call, ct)
        if (call.number == null && ct.phones.size > 1) chooseNumber(call, ct) else render()
    }

    private fun chooseNumber(call: Call, ct: Contact) {
        dialog().setTitle("Quel numéro pour ${ct.name} ?")
            .setItems(ct.phones.map { "${it.type} · ${it.number}" }.toTypedArray()) { _, i ->
                setNumber(call, ct, ct.phones[i].number); render()
            }
            .setNegativeButton("Plus tard") { _, _ -> render() }
            .show()
    }

    private fun pickFromPhone(call: Call) {
        pickingFor = call
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI), REQ_PICK)
        } catch (e: ActivityNotFoundException) {
            toast("Répertoire introuvable.")
        }
    }

    private fun onPicked(call: Call, uri: Uri) {
        try {
            contentResolver.query(uri, arrayOf(PhoneKind.CONTACT_ID, PhoneKind.DISPLAY_NAME_PRIMARY, PhoneKind.NUMBER), null, null, null)?.use { c ->
                if (!c.moveToFirst()) return
                val key = c.getString(0) ?: return
                val name = c.getString(1) ?: call.name
                val num = c.getString(2) ?: return
                val ct = contacts.find { it.key == key } ?: Contact(key, name, mutableListOf(Phone(num, "")))
                assignContact(call, ct, num)
                render()
            }
        } catch (e: Exception) {
            toast("Contact illisible : ${e.message}")
        }
    }

    private fun askNumber(call: Call) {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            hint = "06 12 34 56 78"
            setText(call.number ?: "")
        }
        val box = LinearLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(field, ViewGroup.LayoutParams(-1, -2)) }
        dialog().setTitle("Numéro de ${call.name}")
            .setView(box)
            .setPositiveButton("Enregistrer") { _, _ ->
                val t = field.text.toString().trim()
                if (t.count { it.isDigit() } < 4) return@setPositiveButton toast("Numéro invalide")
                call.contactKey = null
                call.label = call.name
                setNumber(call, null, t)
                render()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    // ======================= Affichage =======================

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radiusDp).toFloat() }

    private fun text(s: String, sizeSp: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun colorFor(name: String): Int {
        var h = 0L
        for (ch in Match.norm(name)) h = (h * 31 + ch.code) and 0xffffffffL
        return Color.parseColor(COLORS[(h % COLORS.size).toInt()])
    }

    private fun buildUi(): View {
        val muted = Color.parseColor("#9CA3AF")
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(BG))
        }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(6))
            addView(text("Mes appels", 26f, bold = true))
            countView = text("", 14f, muted)
            addView(countView)
        })
        banner = text("Autorise l’accès aux contacts pour que l’app trouve tes contacts toute seule. Toucher ici.", 14f).apply {
            background = rounded(Color.parseColor("#7C2D12"), 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener {
                if (shouldShowRequestPermissionRationale(Manifest.permission.READ_CONTACTS) || !prefs.getBoolean("asked", false)) {
                    prefs.edit().putBoolean("asked", true).apply()
                    requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE), REQ_PERMS)
                } else {
                    startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
            }
        }
        root.addView(banner, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), dp(4), dp(16), dp(4)) })

        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(16)) }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))

        undoText = text("", 15f)
        undoBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.parseColor("#374151"), 12)
            setPadding(dp(16), dp(10), dp(8), dp(10))
            visibility = View.GONE
            addView(undoText, LinearLayout.LayoutParams(0, -2, 1f))
            addView(text("ANNULER", 15f, Color.parseColor("#93C5FD"), bold = true).apply {
                setPadding(dp(12), dp(6), dp(12), dp(6)); setOnClickListener { undo() }
            })
        }
        root.addView(undoBar, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(8)) })

        val mic = text("🎤", 34f).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#EF4444")) }
            elevation = dp(6).toFloat()
            contentDescription = "Dicter une commande"
            setOnClickListener { listen() }
        }
        root.addView(mic, LinearLayout.LayoutParams(dp(84), dp(84)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(4) })

        input = EditText(this).apply {
            hint = "ou tape : crée Chris pour béton"
            setHintTextColor(muted)
            setTextColor(Color.WHITE)
            background = rounded(Color.parseColor("#1F2937"), 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_DONE) { submitTyped(); true } else false }
        }
        val ok = text("OK", 16f, bold = true).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.parseColor("#374151"), 12)
            setPadding(dp(18), 0, dp(18), 0)
            setOnClickListener { submitTyped() }
        }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(12), dp(16), dp(16))
            addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ok, LinearLayout.LayoutParams(-2, -1).apply { leftMargin = dp(8) })
        })
        return root
    }

    private fun submitTyped() {
        val t = input.text.toString()
        if (t.isBlank()) return
        add(t)
        input.setText("")
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun render() {
        banner.visibility = if (has(Manifest.permission.READ_CONTACTS)) View.GONE else View.VISIBLE
        countView.text = if (calls.isEmpty()) "" else "${calls.size} appel${if (calls.size > 1) "s" else ""} à faire"
        list.removeAllViews()
        if (calls.isEmpty()) {
            list.addView(text("Aucun appel à faire.\n\nTouche 🎤 et dis par exemple :\n« Crée Chris pour béton »", 16f, Color.parseColor("#9CA3AF")).apply {
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(120), dp(20), 0)
            }, LinearLayout.LayoutParams(-1, -2))
            return
        }
        for (c in calls) list.addView(card(c), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
    }

    private fun card(c: Call): View {
        val ct = contacts.find { it.key == c.contactKey }
        val sugg = if (c.contactKey == null && c.number == null) suggest(c.name).take(5).map { it.first } else emptyList()
        val status = when {
            c.number != null -> "${c.label ?: c.name} · ${c.number}"
            ct != null -> "${ct.name} · choisis le numéro"
            sugg.isNotEmpty() -> "Qui est-ce ? Choisis ci-dessous"
            else -> "Toucher pour choisir le contact"
        }

        val main = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(16), dp(12), dp(16))
            isClickable = true
            setOnClickListener { onCallTap(c) }
            addView(text("📞", 20f).apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(56, 255, 255, 255)) }
            }, LinearLayout.LayoutParams(dp(46), dp(46)).apply { rightMargin = dp(14) })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(c.name, 21f, bold = true))
                if (c.subject.isNotEmpty()) addView(text("pour ${c.subject}", 16f))
                addView(text(status, 13f).apply {
                    if (c.number == null) { paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG; setTypeface(typeface, Typeface.BOLD) }
                    alpha = if (c.number == null) 1f else 0.85f
                })
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }

        fun sideButton(label: String, action: () -> Unit) = text(label, 20f).apply {
            gravity = Gravity.CENTER
            setOnClickListener { action() }
        }
        val side = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(46, 0, 0, 0))
            addView(sideButton("✓") { remove(c) }, LinearLayout.LayoutParams(dp(54), 0, 1f))
            addView(View(this@MainActivity).apply { setBackgroundColor(Color.argb(46, 255, 255, 255)) }, LinearLayout.LayoutParams(-1, 1))
            addView(sideButton("✎") { openChooser(c) }, LinearLayout.LayoutParams(dp(54), 0, 1f))
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(main, LinearLayout.LayoutParams(0, -2, 1f))
            addView(side, LinearLayout.LayoutParams(-2, -1))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(colorFor(c.name), 18)
            clipToOutline = true
            elevation = dp(4).toFloat()
            addView(top)
        }

        // Pastilles : contacts possibles, ou numéros du contact choisi
        val chips = mutableListOf<Pair<String, () -> Unit>>()
        if (c.number == null && ct != null && ct.phones.size > 1) {
            for (p in ct.phones) chips += "${p.type} · ${p.number}" to { setNumber(c, ct, p.number); render() }
        } else if (sugg.isNotEmpty()) {
            for (s in sugg) chips += s.name to { chooseContact(c, s) }
            chips += "Autre…" to { openChooser(c) }
        }
        if (chips.isNotEmpty()) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(16), 0, dp(16), dp(14)) }
            for ((label, action) in chips) {
                val other = label == "Autre…"
                row.addView(text(label, 15f, if (other) Color.WHITE else Color.parseColor("#111827"), bold = true).apply {
                    background = rounded(if (other) Color.argb(64, 0, 0, 0) else Color.argb(237, 255, 255, 255), 999)
                    setPadding(dp(14), dp(9), dp(14), dp(9))
                    setOnClickListener { action() }
                }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
            }
            card.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) })
        }
        return card
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    // ======================= Sauvegarde (reste sur le téléphone) =======================

    private fun saveState() {
        val arr = JSONArray()
        for (c in calls) arr.put(JSONObject().apply {
            put("id", c.id); put("name", c.name); put("subject", c.subject)
            put("contactKey", c.contactKey ?: JSONObject.NULL)
            put("label", c.label ?: JSONObject.NULL)
            put("number", c.number ?: JSONObject.NULL)
        })
        val al = JSONObject()
        for ((k, v) in aliases) al.put(k, JSONArray(v.toList()))
        prefs.edit()
            .putString("calls", arr.toString())
            .putString("aliases", al.toString())
            .putString("preferred", JSONObject(preferred as Map<*, *>).toString())
            .apply()
    }

    private fun loadState() {
        fun JSONObject.str(k: String): String? = if (isNull(k)) null else optString(k)
        try {
            val arr = JSONArray(prefs.getString("calls", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                calls += Call(o.getLong("id"), o.getString("name"), o.optString("subject"), o.str("contactKey"), o.str("label"), o.str("number"))
            }
            val al = JSONObject(prefs.getString("aliases", "{}")!!)
            for (k in al.keys()) {
                val a = al.getJSONArray(k)
                aliases[k] = (0 until a.length()).map { a.getString(it) }.toMutableSet()
            }
            val pr = JSONObject(prefs.getString("preferred", "{}")!!)
            for (k in pr.keys()) preferred[k] = pr.getString(k)
        } catch (e: Exception) {
            toast("Données illisibles, liste remise à zéro.")
        }
    }
}
