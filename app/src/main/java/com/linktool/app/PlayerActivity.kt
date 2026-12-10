package com.linktool.app

import android.app.Activity
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.MediaController
import android.widget.SeekBar
import android.widget.TextView
import android.widget.VideoView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.random.Random

/**
 * Built-in player. Audio gets a real music-player face: big cover
 * art, title/artist, play/pause, next/previous, shuffle and repeat
 * (off/all/one), and a seek bar. Video plays in a VideoView.
 * The audio list plays one after another, endlessly (radio mode):
 * repeat-all wraps to the first track, shuffle picks a random next.
 */
class PlayerActivity : Activity() {

    private lateinit var artView: ImageView
    private lateinit var videoView: VideoView
    private lateinit var titleView: TextView
    private lateinit var artistView: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var currentTime: TextView
    private lateinit var totalTime: TextView
    private lateinit var playPauseButton: Button
    private lateinit var prevButton: Button
    private lateinit var nextButton: Button
    private lateinit var shuffleButton: Button
    private lateinit var repeatButton: Button
    private lateinit var lyricsButton: Button
    private lateinit var closeButton: Button

    private var paths: List<String> = emptyList()
    private var index = 0
    private var mediaPlayer: MediaPlayer? = null
    private var isVideo = false
    private var shuffle = false
    private var repeatMode = 0 // 0 off, 1 all, 2 one
    private var progressJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main)

    private val videoExts = setOf("mp4", "webm", "mkv", "mov", "avi")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        artView = findViewById(R.id.artView)
        videoView = findViewById(R.id.videoView)
        titleView = findViewById(R.id.titleView)
        artistView = findViewById(R.id.artistView)
        seekBar = findViewById(R.id.seekBar)
        currentTime = findViewById(R.id.currentTime)
        totalTime = findViewById(R.id.totalTime)
        playPauseButton = findViewById(R.id.playPauseButton)
        prevButton = findViewById(R.id.prevButton)
        nextButton = findViewById(R.id.nextButton)
        shuffleButton = findViewById(R.id.shuffleButton)
        repeatButton = findViewById(R.id.repeatButton)
        lyricsButton = findViewById(R.id.lyricsButton)
        closeButton = findViewById(R.id.closeButton)

        paths = intent.getStringArrayListExtra("paths") ?: emptyList()
        index = intent.getIntExtra("index", 0)
            .coerceIn(0, maxOf(0, paths.size - 1))
        if (paths.isEmpty()) {
            finish()
            return
        }
        isVideo = File(paths[index]).extension.lowercase(Locale.US) in videoExts
        seekBar.max = 1000
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {
                val mp = mediaPlayer ?: return
                mp.seekTo(s!!.progress * mp.duration / 1000)
            }
        })
        playPauseButton.setOnClickListener { togglePlayPause() }
        prevButton.setOnClickListener { playPrevious() }
        nextButton.setOnClickListener { playNext() }
        shuffleButton.setOnClickListener {
            shuffle = !shuffle
            shuffleButton.text = if (shuffle) "מישן: אָן" else "מישן: אויס"
        }
        repeatButton.setOnClickListener {
            repeatMode = (repeatMode + 1) % 3
            repeatButton.text = when (repeatMode) {
                1 -> "איבערחזרן: אַלץ"
                2 -> "איבערחזרן: איינס"
                else -> "איבערחזרן: אויס"
            }
        }
        closeButton.setOnClickListener { finish() }
        if (isVideo) playVideo() else playAt(index)
    }

    override fun onDestroy() {
        super.onDestroy()
        releasePlayer()
        progressJob?.cancel()
    }

    private fun playVideo() {
        val file = File(paths[index])
        titleView.text = file.name
        artistView.text = ""
        artView.visibility = View.GONE
        seekBar.visibility = View.GONE
        currentTime.visibility = View.GONE
        totalTime.visibility = View.GONE
        playPauseButton.visibility = View.GONE
        prevButton.visibility = View.GONE
        nextButton.visibility = View.GONE
        shuffleButton.visibility = View.GONE
        repeatButton.visibility = View.GONE
        lyricsButton.visibility = View.GONE
        videoView.visibility = View.VISIBLE
        videoView.setVideoPath(file.absolutePath)
        videoView.setMediaController(MediaController(this))
        videoView.start()
    }

    private fun playAt(i: Int) {
        index = i
        releasePlayer()
        val file = File(paths[index])
        val meta = MediaMeta.read(file)
        titleView.text = meta?.title?.takeIf { it.isNotBlank() } ?: file.name
        artistView.text = listOf(meta?.artist ?: "", meta?.album ?: "")
            .filter { it.isNotBlank() }.joinToString(" • ")
        val artFile = MediaMeta.artFileFor(file)
        if (artFile.exists()) {
            val bmp = BitmapFactory.decodeFile(artFile.path)
            artView.setImageBitmap(bmp)
        } else {
            artView.setImageBitmap(null)
        }
        if (meta != null && meta.artist.isNotBlank() && meta.title.isNotBlank()) {
            lyricsButton.visibility = View.VISIBLE
            lyricsButton.setOnClickListener {
                LyricsFetcher.show(this, meta.artist, meta.title)
            }
        } else {
            lyricsButton.visibility = View.GONE
        }
        try {
            mediaPlayer = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnPreparedListener {
                    it.start()
                    playPauseButton.text = "פּויזע"
                    startProgressUpdates()
                }
                setOnCompletionListener { onTrackFinished() }
                setOnErrorListener { _, _, _ ->
                    onTrackFinished()
                    true
                }
                prepareAsync()
            }
        } catch (e: Exception) {
            onTrackFinished()
        }
    }

    private fun togglePlayPause() {
        val mp = mediaPlayer
        if (mp == null) {
            playAt(index)
            return
        }
        if (mp.isPlaying) {
            mp.pause()
            playPauseButton.text = "שפּילן"
        } else {
            mp.start()
            playPauseButton.text = "פּויזע"
        }
    }

    private fun onTrackFinished() {
        if (repeatMode == 2) {
            playAt(index)
            return
        }
        val next = nextIndex() ?: run {
            playPauseButton.text = "שפּילן"
            stopProgressUpdates()
            return
        }
        playAt(next)
    }

    private fun nextIndex(): Int? {
        if (paths.size <= 1) return if (repeatMode == 1) 0 else null
        if (shuffle) {
            var n = index
            while (n == index) n = Random.nextInt(paths.size)
            return n
        }
        val n = index + 1
        return if (n < paths.size) n else if (repeatMode == 1) 0 else null
    }

    private fun playNext() {
        nextIndex()?.let { playAt(it) }
    }

    private fun playPrevious() {
        val mp = mediaPlayer
        if (mp != null && mp.currentPosition > 3000) {
            mp.seekTo(0)
            return
        }
        val prev = if (index > 0) index - 1
        else if (repeatMode == 1) paths.size - 1 else 0
        playAt(prev)
    }

    private fun startProgressUpdates() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (true) {
                delay(500)
                val mp = mediaPlayer ?: break
                if (!mp.isPlaying) continue
                val duration = mp.duration
                if (duration > 0) {
                    seekBar.progress = mp.currentPosition * 1000 / duration
                    currentTime.text = formatTime(mp.currentPosition)
                    totalTime.text = formatTime(duration)
                }
            }
        }
    }

    private fun stopProgressUpdates() {
        progressJob?.cancel()
        progressJob = null
    }

    private fun releasePlayer() {
        stopProgressUpdates()
        mediaPlayer?.release()
        mediaPlayer = null
    }

    private fun formatTime(ms: Int): String {
        val totalSeconds = ms / 1000
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }
}
