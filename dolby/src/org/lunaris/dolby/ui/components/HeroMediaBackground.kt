/*
 * Copyright (C) 2026 ZetyaWyn [Flying Squirrel]
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.ui.components

import android.content.Context
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.ImageView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

data class HeroMediaItem(
    val file: File,
    val isVideo: Boolean,
)

object HeroMediaStore {
    private const val TAG = "HeroMediaStore"
    private const val PREFS_NAME = "dolby_hero_media_prefs"
    private const val KEY_FILE_DOLBY = "hero_file_dolby"
    private const val KEY_VIDEO_DOLBY = "hero_video_dolby"
    private const val KEY_FILE_MISOUND = "hero_file_misound"
    private const val KEY_VIDEO_MISOUND = "hero_video_misound"
    private val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "webm", "mkv", "mov", "3gp", "3gpp", "avi", "ts")

    private fun fileKey(isMiSound: Boolean) = if (isMiSound) KEY_FILE_MISOUND else KEY_FILE_DOLBY
    private fun videoKey(isMiSound: Boolean) = if (isMiSound) KEY_VIDEO_MISOUND else KEY_VIDEO_DOLBY

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    private fun stripAudioTrack(inputFile: File, outputFile: File): Boolean {
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var dataSource: FileMediaDataSource? = null
        return try {
            extractor = MediaExtractor()
            dataSource = FileMediaDataSource(inputFile)
            extractor.setDataSource(dataSource)

            var videoTrackIndex = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrackIndex = i
                    videoFormat = format
                    break
                }
            }
            if (videoTrackIndex < 0 || videoFormat == null) return false

            var rotation = 0
            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                rotation = videoFormat.getInteger(MediaFormat.KEY_ROTATION)
            } else {
                val retriever = MediaMetadataRetriever()
                runCatching {
                    retriever.setDataSource(FileMediaDataSource(inputFile))
                    rotation = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
                    )?.toIntOrNull() ?: 0
                }
                runCatching { retriever.release() }
            }

            extractor.selectTrack(videoTrackIndex)
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) {
                muxer.setOrientationHint(rotation)
            }
            val muxerTrackIndex = muxer.addTrack(videoFormat)
            muxer.start()

            val maxSize = if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(256 * 1024)
            } else {
                1024 * 1024
            }
            val buffer = ByteBuffer.allocate(maxSize)
            val bufferInfo = MediaCodec.BufferInfo()

            while (true) {
                bufferInfo.offset = 0
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = extractor.sampleTime
                val sampleFlags = extractor.sampleFlags
                bufferInfo.flags = if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
                extractor.advance()
            }

            muxer.stop()
            outputFile.exists() && outputFile.length() > 0L
        } catch (t: Throwable) {
            Log.w(TAG, "Video-only remux failed, falling back to original file", t)
            outputFile.delete()
            false
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor?.release() }
            runCatching { dataSource?.close() }
        }
    }

    fun getMedia(context: Context, isMiSound: Boolean): HeroMediaItem? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val name = prefs.getString(fileKey(isMiSound), null) ?: return null
        val file = File(context.filesDir, name)
        if (!file.exists() || file.length() <= 0L) {
            return null
        }
        val ext = file.extension.lowercase()
        val isVideo = prefs.getBoolean(videoKey(isMiSound), false) || ext in VIDEO_EXTENSIONS
        return HeroMediaItem(file = file, isVideo = isVideo)
    }

    suspend fun importMedia(context: Context, uri: Uri, isMiSound: Boolean): HeroMediaItem? =
        withContext(Dispatchers.IO) {
            runCatching {
                val resolver = context.contentResolver
                val mime = resolver.getType(uri)?.lowercase() ?: ""
                val displayName = queryDisplayName(context, uri) ?: uri.lastPathSegment ?: ""
                val extFromName = displayName.substringAfterLast('.', "").lowercase()
                val extFromMime = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.lowercase()
                val isVideo = mime.startsWith("video/") || extFromName in VIDEO_EXTENSIONS || extFromMime in VIDEO_EXTENSIONS
                val ext = when {
                    extFromMime != null && extFromMime.isNotBlank() -> extFromMime
                    extFromName.isNotBlank() && extFromName.length <= 5 -> extFromName
                    isVideo -> "mp4"
                    else -> "img"
                }
                val prefix = if (isMiSound) "hero_misound_" else "hero_dolby_"
                val stamp = System.currentTimeMillis()
                val rawFile = File(context.filesDir, "${prefix}${stamp}_raw.$ext")

                resolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(rawFile).use { output ->
                        input.copyTo(output)
                    }
                } ?: return@runCatching null

                if (!rawFile.exists() || rawFile.length() <= 0L) {
                    rawFile.delete()
                    return@runCatching null
                }

                val finalFile: File
                if (isVideo) {
                    val silentFile = File(context.filesDir, "${prefix}${stamp}.mp4")
                    if (stripAudioTrack(rawFile, silentFile)) {
                        rawFile.delete()
                        finalFile = silentFile
                    } else {
                        val fallbackFile = File(context.filesDir, "${prefix}${stamp}.$ext")
                        if (rawFile.renameTo(fallbackFile)) {
                            finalFile = fallbackFile
                        } else {
                            finalFile = rawFile
                        }
                    }
                } else {
                    val imageFile = File(context.filesDir, "${prefix}${stamp}.$ext")
                    if (rawFile.renameTo(imageFile)) {
                        finalFile = imageFile
                    } else {
                        finalFile = rawFile
                    }
                }

                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val previous = prefs.getString(fileKey(isMiSound), null)
                prefs.edit()
                    .putString(fileKey(isMiSound), finalFile.name)
                    .putBoolean(videoKey(isMiSound), isVideo)
                    .apply()

                if (previous != null && previous != finalFile.name) {
                    File(context.filesDir, previous).delete()
                }

                Log.i(TAG, "Imported hero media: ${finalFile.name} (isVideo=$isVideo, mime=$mime)")
                HeroMediaItem(file = finalFile, isVideo = isVideo)
            }.onFailure {
                Log.w(TAG, "Failed to import hero media", it)
            }.getOrNull()
        }

    fun clearMedia(context: Context, isMiSound: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val previous = prefs.getString(fileKey(isMiSound), null)
        prefs.edit()
            .remove(fileKey(isMiSound))
            .remove(videoKey(isMiSound))
            .apply()
        if (previous != null) {
            File(context.filesDir, previous).delete()
        }
    }
}

private class FileMediaDataSource(file: File) : MediaDataSource() {
    private val lock = Any()
    private val raf = RandomAccessFile(file, "r")
    private val fileLength = file.length()
    @Volatile
    private var closed = false

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || position < 0L || position >= fileLength) return -1
        if (size <= 0) return 0
        synchronized(lock) {
            if (closed) return -1
            val remaining = (fileLength - position).coerceAtMost(size.toLong()).toInt()
            if (remaining <= 0) return -1
            raf.seek(position)
            return raf.read(buffer, offset, remaining)
        }
    }

    override fun getSize(): Long = fileLength

    override fun close() {
        synchronized(lock) {
            if (!closed) {
                closed = true
                runCatching { raf.close() }
            }
        }
    }
}

@Composable
fun HeroMediaBackground(
    media: HeroMediaItem,
    playing: Boolean,
    modifier: Modifier = Modifier,
) {
    key(media.file.absolutePath, media.isVideo) {
        if (media.isVideo) {
            HeroVideoBackground(
                file = media.file,
                playing = playing,
                modifier = modifier,
            )
        } else {
            HeroImageBackground(
                file = media.file,
                playing = playing,
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun HeroImageBackground(
    file: File,
    playing: Boolean,
    modifier: Modifier = Modifier,
) {
    var drawable by remember(file.absolutePath) { mutableStateOf<Drawable?>(null) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember { mutableStateOf(true) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> resumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(file.absolutePath) {
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                val source = ImageDecoder.createSource(file)
                ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    val maxDim = 1080
                    val w = info.size.width
                    val h = info.size.height
                    if (w > maxDim || h > maxDim) {
                        val scale = maxDim.toFloat() / maxOf(w, h).toFloat()
                        decoder.setTargetSize(
                            (w * scale).toInt().coerceAtLeast(1),
                            (h * scale).toInt().coerceAtLeast(1),
                        )
                    }
                }
            }.getOrNull()
        }
        drawable = decoded
    }

    LaunchedEffect(drawable, playing, resumed) {
        val anim = drawable as? AnimatedImageDrawable ?: return@LaunchedEffect
        if (playing && resumed) {
            anim.start()
        } else {
            anim.stop()
        }
    }

    DisposableEffect(drawable) {
        onDispose {
            (drawable as? AnimatedImageDrawable)?.stop()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            ImageView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
        },
        update = { imageView ->
            imageView.setImageDrawable(drawable)
            val anim = drawable as? AnimatedImageDrawable
            if (anim != null) {
                if (playing && resumed) anim.start() else anim.stop()
            }
        },
    )
}

@Composable
private fun HeroVideoBackground(
    file: File,
    playing: Boolean,
    modifier: Modifier = Modifier,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember { mutableStateOf(true) }
    val shouldPlay = playing && resumed
    val latestShouldPlay by rememberUpdatedState(shouldPlay)
    val playerHolder = remember(file.absolutePath) { VideoPlayerHolder() }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> resumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(shouldPlay, file.absolutePath) {
        playerHolder.updatePlayback(shouldPlay)
    }

    DisposableEffect(file.absolutePath) {
        onDispose {
            playerHolder.release()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                isOpaque = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surfaceTexture: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) {
                        playerHolder.attach(
                            textureView = this@apply,
                            surfaceTexture = surfaceTexture,
                            file = file,
                            viewWidth = width,
                            viewHeight = height,
                            shouldPlay = latestShouldPlay,
                        )
                    }

                    override fun onSurfaceTextureSizeChanged(
                        surfaceTexture: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) {
                        playerHolder.updateTransform(this@apply, width, height)
                    }

                    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                        playerHolder.release()
                        return true
                    }

                    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
                }
            }
        },
        update = { textureView ->
            val st = textureView.surfaceTexture
            if (textureView.isAvailable && st != null && !playerHolder.isAttached()) {
                playerHolder.attach(
                    textureView = textureView,
                    surfaceTexture = st,
                    file = file,
                    viewWidth = textureView.width,
                    viewHeight = textureView.height,
                    shouldPlay = latestShouldPlay,
                )
            } else {
                playerHolder.updatePlayback(latestShouldPlay)
            }
        },
    )
}

private class VideoPlayerHolder {
    private var mediaPlayer: MediaPlayer? = null
    private var dataSource: FileMediaDataSource? = null
    private var surface: Surface? = null
    private var prepared = false
    private var desiredPlay = false
    private var videoWidth = 0
    private var videoHeight = 0

    fun isAttached(): Boolean = mediaPlayer != null

    fun attach(
        textureView: TextureView,
        surfaceTexture: SurfaceTexture,
        file: File,
        viewWidth: Int,
        viewHeight: Int,
        shouldPlay: Boolean,
    ) {
        release()
        desiredPlay = shouldPlay
        val newSurface = Surface(surfaceTexture)
        surface = newSurface
        val player = MediaPlayer()
        mediaPlayer = player
        runCatching {
            val source = FileMediaDataSource(file)
            dataSource = source
            player.setDataSource(source)
            player.setSurface(newSurface)
            player.isLooping = true
            player.setVolume(0f, 0f)
            player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
            player.setOnVideoSizeChangedListener { _, w, h ->
                videoWidth = w
                videoHeight = h
                textureView.post {
                    updateTransform(
                        textureView,
                        textureView.width.coerceAtLeast(viewWidth),
                        textureView.height.coerceAtLeast(viewHeight),
                    )
                }
            }
            player.setOnCompletionListener { mp ->
                if (desiredPlay && prepared) {
                    runCatching {
                        mp.seekTo(0)
                        mp.start()
                    }
                }
            }
            player.setOnErrorListener { _, what, extra ->
                Log.w("HeroVideoBackground", "MediaPlayer error what=$what extra=$extra file=${file.name}")
                release()
                true
            }
            player.setOnPreparedListener { mp ->
                prepared = true
                videoWidth = mp.videoWidth
                videoHeight = mp.videoHeight
                runCatching {
                    mp.trackInfo.forEachIndexed { index, info ->
                        if (info.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                            mp.deselectTrack(index)
                        }
                    }
                }
                mp.setVolume(0f, 0f)
                textureView.post {
                    updateTransform(
                        textureView,
                        textureView.width.coerceAtLeast(viewWidth),
                        textureView.height.coerceAtLeast(viewHeight),
                    )
                }
                if (desiredPlay) {
                    mp.start()
                } else {
                    mp.seekTo(1)
                }
            }
            player.prepareAsync()
        }.onFailure {
            Log.w("HeroVideoBackground", "Failed to prepare video ${file.name}", it)
            release()
        }
    }

    fun updateTransform(textureView: TextureView, viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
        val videoRatio = videoWidth.toFloat() / videoHeight.toFloat()
        val scaleX: Float
        val scaleY: Float
        if (videoRatio > viewRatio) {
            scaleX = videoRatio / viewRatio
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = viewRatio / videoRatio
        }
        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f)
        textureView.setTransform(matrix)
    }

    fun updatePlayback(shouldPlay: Boolean) {
        desiredPlay = shouldPlay
        val mp = mediaPlayer ?: return
        if (!prepared) return
        runCatching {
            if (shouldPlay && !mp.isPlaying) {
                mp.start()
            } else if (!shouldPlay && mp.isPlaying) {
                mp.pause()
            }
        }
    }

    fun release() {
        prepared = false
        val mp = mediaPlayer
        mediaPlayer = null
        if (mp != null) {
            runCatching {
                if (mp.isPlaying) mp.stop()
            }
            runCatching { mp.release() }
        }
        val ds = dataSource
        dataSource = null
        if (ds != null) {
            runCatching { ds.close() }
        }
        val s = surface
        surface = null
        if (s != null) {
            runCatching { s.release() }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HeroBackgroundPickerSheet(
    title: String,
    isMiSound: Boolean,
    customMedia: HeroMediaItem?,
    onPickMedia: () -> Unit,
    onResetDefault: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Card background",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(156.dp),
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    if (customMedia != null) {
                        HeroMediaBackground(
                            media = customMedia,
                            playing = true,
                            modifier = Modifier.fillMaxSize(),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(
                                            Color.Transparent,
                                            Color.Black.copy(alpha = 0.25f),
                                            Color.Black.copy(alpha = 0.72f),
                                        )
                                    )
                                )
                        )
                    } else {
                        AtmosRingGraphic(
                            enabled = true,
                            ringColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            accentColor = MaterialTheme.colorScheme.primary,
                            isMiSound = isMiSound,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(104.dp)
                                .align(Alignment.TopCenter)
                                .padding(top = 12.dp),
                        )
                    }
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = if (customMedia != null) Color.White else MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { onPickMedia() },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PhotoLibrary,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Text(
                            text = "Choose image, GIF, or video",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                if (customMedia != null) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { onResetDefault() },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.RestartAlt,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp),
                            )
                            Text(
                                text = "Reset to default animation",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}
