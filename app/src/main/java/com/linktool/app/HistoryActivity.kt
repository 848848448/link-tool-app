package com.linktool.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * History: every link ever submitted (link, date, result); one tap
 * re-runs it in MainActivity (which starts the download at once).
 */
class HistoryActivity : Activity() {

    private lateinit var historyList: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        historyList = findViewById(R.id.historyList)
        findViewById<Button>(R.id.clearButton).setOnClickListener {
            HistoryStore.clear(this)
            load()
        }
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun load() {
        val entries = HistoryStore.load(this)
        historyList.removeAllViews()
        if (entries.isEmpty()) {
            historyList.addView(TextView(this).apply { text = "נאָך קיין היסטאָריע" })
            return
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        for (entry in entries) {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val linkView = TextView(this).apply { text = entry.link }
            val metaView = TextView(this).apply {
                text = fmt.format(Date(entry.date)) + " — " + entry.result
            }
            val rerun = Button(this).apply {
                text = "פּרוּווט ווידער"
                setOnClickListener {
                    val intent = Intent(this@HistoryActivity, MainActivity::class.java)
                    intent.putExtra("link", entry.link)
                    startActivity(intent)
                }
            }
            container.addView(linkView)
            container.addView(metaView)
            container.addView(rerun)
            historyList.addView(container)
        }
    }
}
