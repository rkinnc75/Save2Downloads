package com.example.save2downloads

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.content.pm.PackageManager
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.InputType
import android.widget.Toast
import android.widget.EditText
import android.widget.LinearLayout
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        const val CHANNEL_ID = "save2downloads"
        private const val STATE_PENDING = "pending_uris"
        private const val STATE_AWAIT_PERMS = "await_perms"
        private const val REQ_PERMS = 1
    }

    // File copies run off the main thread so large files can't ANR the UI.
    private val worker = Executors.newSingleThreadExecutor()
    private var progress: AlertDialog? = null
    private var awaitingPerms = false

    private val queue = ArrayDeque<Uri>()
    private var currentUri: Uri? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        createNotificationChannel()

        // After recreation (e.g. rotation) resume with what was still unsaved
        // instead of re-reading the original intent and prompting from scratch.
        @Suppress("DEPRECATION")
        val restored = savedInstanceState?.getParcelableArrayList<Uri>(STATE_PENDING)
        val uris = restored ?: collectUris(intent)
        if (uris.isEmpty()) {
            finish()
            return
        }
        queue.addAll(uris)

        if (savedInstanceState?.getBoolean(STATE_AWAIT_PERMS) == true) {
            // Recreated while the permission prompt was up: the result is
            // redelivered to onRequestPermissionsResult.
            awaitingPerms = true
            return
        }
        val missing = missingPermissions()
        if (missing.isEmpty()) {
            processQueue()
        } else {
            awaitingPerms = true
            requestPermissions(missing.toTypedArray(), REQ_PERMS)
        }
    }

    /** Runtime permissions this device needs (none below API 23: granted at install). */
    private fun missingPermissions(): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return emptyList()
        val needed = ArrayList<String>()
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        return needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        awaitingPerms = false
        // Storage is required to save on old Android; notifications are optional.
        val storageDenied = Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        if (storageDenied) {
            Toast.makeText(this, "Storage permission is needed to save files", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        processQueue()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val pending = ArrayList<Uri>()
        currentUri?.let { pending.add(it) }
        pending.addAll(queue)
        outState.putParcelableArrayList(STATE_PENDING, pending)
        outState.putBoolean(STATE_AWAIT_PERMS, awaitingPerms)
    }

    override fun onDestroy() {
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        dialog = null
        progress?.dismiss()
        progress = null
        worker.shutdown() // lets an in-flight copy finish
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun collectUris(intent: Intent?): List<Uri> {
        val result = LinkedHashSet<Uri>()
        when (intent?.action) {
            Intent.ACTION_SEND ->
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { result.add(it) }
            Intent.ACTION_SEND_MULTIPLE ->
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { result.addAll(it.filterIsInstance<Uri>()) }
            Intent.ACTION_VIEW -> intent.data?.let { result.add(it) }
        }
        // Some senders (and "Open with" for multiple files) only supply ClipData.
        intent?.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { result.add(it) }
        }
        return result.toList()
    }

    /** Prompts for one file at a time; moves to the next after Save/Cancel. */
    private fun processQueue() {
        val next = queue.removeFirstOrNull()
        currentUri = next
        if (next == null) {
            finish()
            return
        }
        promptAndSave(next, queue.size) { processQueue() }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Save2Downloads", NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "File save notifications"
                setSound(null, null)
                enableVibration(false)
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun promptAndSave(sourceUri: Uri, remaining: Int, onDone: () -> Unit) {
        val defaultName = sanitizeFileName(getFileName(sourceUri) ?: "").ifEmpty { "shared_file" }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 30, 50, 0)
        }

        val input = EditText(this).apply {
            setText(defaultName)
            setSelectAllOnFocus(true)
            inputType = InputType.TYPE_CLASS_TEXT
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        layout.addView(input)

        val builder = AlertDialog.Builder(this)
            .setTitle(if (remaining > 0) "Save to Downloads ($remaining more)" else "Save to Downloads")
            .setMessage("Edit filename if needed:")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val chosenName = sanitizeFileName(input.text.toString()).ifEmpty { defaultName }.ifEmpty { "shared_file" }
                // The copy is in flight: don't re-prompt this file if we get recreated.
                currentUri = null
                progress = AlertDialog.Builder(this)
                    .setMessage("Saving $chosenName…")
                    .setCancelable(false)
                    .show()
                worker.execute {
                    // Below Android 10 we pick a free name ourselves. On 10+ we can't see
                    // files other apps put in Downloads, so MediaStore picks it and
                    // saveFile reports the name it actually stored.
                    val wantedName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) chosenName
                        else resolveUniqueName(chosenName)
                    val saved = saveFile(sourceUri, wantedName)
                    val savedUri = saved?.first
                    val finalName = saved?.second ?: wantedName
                    runOnUiThread {
                        progress?.dismiss()
                        progress = null
                        if (savedUri != null) {
                            showSavedNotification(finalName, savedUri)
                        } else {
                            Toast.makeText(this, "Could not save $finalName", Toast.LENGTH_LONG).show()
                        }
                        // If we were destroyed meanwhile, the remaining queue was
                        // saved with the instance state and is resumed there.
                        if (!isFinishing && !isDestroyed) onDone()
                    }
                }
            }
            .setNegativeButton("Skip") { _, _ -> onDone() }
            // Back / tap outside skips just this file rather than dropping the whole batch.
            .setOnCancelListener { onDone() }
        if (remaining > 0) {
            builder.setNeutralButton("Stop") { _, _ -> finish() }
        }
        dialog = builder.show()
    }

    /** Drops any directory part ("../x", "a/b") and control characters from a file name. */
    private fun sanitizeFileName(raw: String): String {
        val leaf = raw.substringAfterLast('/').substringAfterLast('\\')
        val clean = leaf.filter { !it.isISOControl() }.trim()
        return if (clean == "." || clean == "..") "" else clean
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: Exception) { null }

    private fun resolveUniqueName(desiredName: String): String {
        if (!fileExistsInDownloads(desiredName)) return desiredName
        val dotIndex = desiredName.lastIndexOf('.')
        val base = if (dotIndex > 0) desiredName.substring(0, dotIndex) else desiredName
        val ext = if (dotIndex > 0) desiredName.substring(dotIndex) else ""
        var n = 1
        while (true) {
            val candidate = "$base ($n)$ext"
            if (!fileExistsInDownloads(candidate)) return candidate
            n++
        }
    }

    private fun fileExistsInDownloads(fileName: String): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(MediaStore.Downloads._ID)
            val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf(fileName, "%${Environment.DIRECTORY_DOWNLOADS}%")
            contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection, selection, selectionArgs, null
            )?.use { it.count > 0 } ?: false
        } else {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), fileName).exists()
        }
    }

    private fun saveFile(sourceUri: Uri, fileName: String): Pair<Uri, String>? {
        var pendingUri: Uri? = null
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, contentResolver.getType(sourceUri) ?: "*/*")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val destUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                pendingUri = destUri
                destUri?.let { uri ->
                    val input = contentResolver.openInputStream(sourceUri)
                        ?: throw java.io.IOException("Cannot open source")
                    input.use {
                        val output = contentResolver.openOutputStream(uri)
                            ?: throw java.io.IOException("Cannot open destination")
                        output.use { out -> it.copyTo(out) }
                    }
                    contentResolver.update(uri, ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }, null, null)
                }
                destUri?.let { it to (queryDisplayName(it) ?: fileName) }
            } else {
                val destFile = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    fileName
                )
                contentResolver.openInputStream(sourceUri)?.use { input ->
                    FileOutputStream(destFile).use { output -> input.copyTo(output) }
                }
                FileProvider.getUriForFile(this, "$packageName.fileprovider", destFile) to fileName
            }
        } catch (e: Exception) {
            pendingUri?.let { try { contentResolver.delete(it, null, null) } catch (ignored: Exception) {} }
            null
        }
    }

    private fun showSavedNotification(fileName: String, fileUri: Uri) {
        val viewIntent = Intent(Intent.ACTION_VIEW, fileUri).apply {
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        // This app also handles VIEW, so exclude ourselves from the chooser to
        // avoid re-saving the file we just saved.
        val intent = Intent.createChooser(viewIntent, null).apply {
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                putExtra(
                    Intent.EXTRA_EXCLUDE_COMPONENTS,
                    arrayOf(ComponentName(this@MainActivity, MainActivity::class.java))
                )
            }
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setContentTitle("Saved to Downloads")
            .setContentText(fileName)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setTimeoutAfter(5000)
        }

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(System.currentTimeMillis().toInt(), builder.build())
    }

    private fun getFileName(uri: Uri): String? {
        return when (uri.scheme) {
            "content" -> {
                var cursor: Cursor? = null
                try {
                    cursor = contentResolver.query(uri, null, null, null, null)
                    if (cursor != null && cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else null
                } catch (e: Exception) {
                    null
                } finally { cursor?.close() }
            }
            "file" -> uri.lastPathSegment
            else -> null
        }
    }
}
