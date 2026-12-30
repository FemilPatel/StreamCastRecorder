package com.streamcast.recorder.ui

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File

object RecordingsDialog {

    data class VideoItem(val name: String, val uri: Uri)

    fun show(context: Context) {
        val items = queryRecordings(context)
        if (items.isEmpty()) {
            MaterialAlertDialogBuilder(context)
                .setTitle("Recorded Videos")
                .setMessage("No recordings found yet in Movies/StreamCastRecorder.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        val labels = items.map { it.name }.toTypedArray()
        MaterialAlertDialogBuilder(context)
            .setTitle("Recorded Videos (${items.size})")
            .setItems(labels) { _, which ->
                val video = items[which]
                val playIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(video.uri, "video/mp4")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runCatching {
                    context.startActivity(Intent.createChooser(playIntent, "Play ${video.name}"))
                }.onFailure {
                    Toast.makeText(context, "No video player found", Toast.LENGTH_SHORT).show()
                }
            }
            .setPositiveButton("Close", null)
            .show()
    }

    private fun queryRecordings(context: Context): List<VideoItem> {
        val list = mutableListOf<VideoItem>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.RELATIVE_PATH
            )
            val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("%StreamCastRecorder%")
            val sort = "${MediaStore.Video.Media.DATE_ADDED} DESC"

            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                sort
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol)
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                    list.add(VideoItem(name, uri))
                }
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "StreamCastRecorder"
            )
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { file ->
                if (file.extension.equals("mp4", ignoreCase = true)) {
                    list.add(VideoItem(file.name, Uri.fromFile(file)))
                }
            }
        }
        return list
    }
}
