package com.triovision.foldersync

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.triovision.foldersync.databinding.ActivityMainBinding
import com.triovision.foldersync.databinding.RowFolderBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private class Item(val uri: Uri, val size: Long, val display: String, val remotePath: String)

    private lateinit var b: ActivityMainBinding
    private lateinit var store: TokenStore
    private lateinit var auth: AuthManager
    private lateinit var graph: GraphClient

    private val folders = mutableListOf<Uri>()
    private val logLines = ArrayDeque<String>()
    private var uploadJob: Job? = null
    private var busy = false

    private val prefs by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) addFolder(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        val http = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
        store = TokenStore(this)
        auth = AuthManager(store, http)
        graph = GraphClient(http, auth)

        b.etPath.setText(prefs.getString("dest", ""))
        restoreFolders()

        b.btnSignIn.setOnClickListener { auth.signIn(this) }
        b.btnSignOut.setOnClickListener {
            auth.signOut()
            updateControls()
            status("Signed out.")
        }
        b.btnPaste.setOnClickListener { pastePath() }
        b.btnCheck.setOnClickListener { checkPath() }
        b.btnAddFolder.setOnClickListener { pickFolder.launch(null) }
        b.btnUpload.setOnClickListener { startUpload() }
        b.btnCancel.setOnClickListener { uploadJob?.cancel() }

        handleIntent(intent)
        updateControls()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    // ---------------- sign-in ----------------

    private fun handleIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "folderbridge" || data.host != "auth") return
        intent.data = null
        if (!auth.hasPendingSignIn()) return
        lifecycleScope.launch {
            status("Finishing sign-in…")
            try {
                auth.handleRedirect(data)
                store.userName = try { graph.me() } catch (_: Exception) { null }
                status("Signed in.")
            } catch (e: Exception) {
                status("Sign-in failed: ${e.message}")
            }
            updateControls()
        }
    }

    // ---------------- destination path ----------------

    private fun pastePath() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrBlank()) {
            toast("Clipboard is empty")
        } else {
            b.etPath.setText(normalizeRemotePath(text))
        }
    }

    private fun checkPath() {
        val path = normalizeRemotePath(b.etPath.text.toString())
        b.etPath.setText(path)
        lifecycleScope.launch {
            status("Checking…")
            try {
                status(
                    when (graph.checkFolder(path)) {
                        FolderState.EXISTS -> "✓ Folder exists in OneDrive."
                        FolderState.MISSING -> "Folder doesn't exist yet – it will be created when you upload."
                        FolderState.IS_FILE -> "That path is a file, not a folder."
                    }
                )
            } catch (e: Exception) {
                status("Could not check path: ${e.message}")
            }
        }
    }

    // ---------------- local folders ----------------

    private fun addFolder(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) { }
        if (folders.contains(uri)) {
            toast("Folder already added")
            return
        }
        folders.add(uri)
        saveFolders()
        renderFolders()
    }

    private fun restoreFolders() {
        val granted = contentResolver.persistedUriPermissions.map { it.uri }.toSet()
        prefs.getString("folders", "").orEmpty().split("\n")
            .filter { it.isNotBlank() }
            .map { Uri.parse(it) }
            .filter { it in granted }
            .forEach { folders.add(it) }
        renderFolders()
    }

    private fun saveFolders() {
        prefs.edit().putString("folders", folders.joinToString("\n") { it.toString() }).apply()
    }

    private fun renderFolders() {
        b.llFolders.removeAllViews()
        b.tvNoFolders.visibility = if (folders.isEmpty()) View.VISIBLE else View.GONE
        for (uri in folders) {
            val row = RowFolderBinding.inflate(layoutInflater, b.llFolders, false)
            row.tvFolderName.text = DocumentFile.fromTreeUri(this, uri)?.name ?: uri.lastPathSegment ?: uri.toString()
            row.btnRemove.setOnClickListener {
                if (busy) return@setOnClickListener
                folders.remove(uri)
                try {
                    contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) { }
                saveFolders()
                renderFolders()
                updateControls()
            }
            b.llFolders.addView(row.root)
        }
        updateControls()
    }

    // ---------------- upload ----------------

    private fun startUpload() {
        if (!auth.isSignedIn()) { toast("Sign in to OneDrive first"); return }
        if (folders.isEmpty()) { toast("Add at least one folder"); return }
        val dest = normalizeRemotePath(b.etPath.text.toString())
        b.etPath.setText(dest)
        prefs.edit().putString("dest", dest).apply()
        val useSubfolder = b.cbSubfolder.isChecked
        uploadJob = lifecycleScope.launch { runUpload(dest, useSubfolder) }
    }

    private suspend fun runUpload(dest: String, useSubfolder: Boolean) {
        setBusy(true)
        logLines.clear()
        b.tvLog.text = ""
        var ok = 0
        var failed = 0
        try {
            status("Scanning folders…")
            val items = withContext(Dispatchers.IO) { collect(dest, useSubfolder) }
            if (items.isEmpty()) {
                status("No files found in the selected folders.")
                return
            }
            val totalBytes = items.sumOf { it.size }
            var doneBytes = 0L
            log("Uploading ${items.size} files (${Formatter.formatFileSize(this, totalBytes)}) to OneDrive/${dest.ifEmpty { "" }}")

            for ((index, item) in items.withIndex()) {
                currentCoroutineContext().ensureActive()
                status("Uploading ${index + 1} of ${items.size}: ${item.display}")
                try {
                    graph.uploadFile(contentResolver, item.uri, item.size, item.remotePath) { delta ->
                        doneBytes += delta
                        val d = doneBytes
                        runOnUiThread { updateProgress(d, totalBytes, index, items.size) }
                    }
                    ok++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: NotSignedInException) {
                    failed += items.size - index
                    log("Session expired – please sign in again.")
                    status("Stopped: sign in again, then retry. $ok uploaded.")
                    updateControls()
                    return
                } catch (e: Exception) {
                    failed++
                    log("FAILED ${item.display}: ${e.message}")
                }
                updateProgress(doneBytes, totalBytes, index + 1, items.size)
            }
            status("Done. $ok uploaded, $failed failed.")
        } catch (e: CancellationException) {
            status("Cancelled. $ok uploaded, $failed failed.")
            throw e
        } finally {
            setBusy(false)
        }
    }

    private fun collect(dest: String, useSubfolder: Boolean): List<Item> {
        val out = mutableListOf<Item>()
        for (uri in folders) {
            val root = DocumentFile.fromTreeUri(this, uri) ?: continue
            val base = buildString {
                if (dest.isNotEmpty()) append(dest).append('/')
                if (useSubfolder) append(sanitizeName(root.name ?: "folder")).append('/')
            }
            walk(root, "", base, out)
        }
        return out
    }

    private fun walk(dir: DocumentFile, rel: String, base: String, out: MutableList<Item>) {
        for (c in dir.listFiles()) {
            val name = sanitizeName(c.name ?: continue)
            when {
                c.isDirectory -> walk(c, "$rel$name/", base, out)
                c.isFile -> out.add(Item(c.uri, c.length(), "$rel$name", "$base$rel$name"))
            }
        }
    }

    // ---------------- UI helpers ----------------

    private fun updateProgress(done: Long, total: Long, fileIndex: Int, fileCount: Int) {
        val permille = if (total > 0) (done * 1000 / total) else (fileIndex * 1000L / fileCount)
        b.progress.progress = permille.toInt().coerceIn(0, 1000)
    }

    private fun setBusy(value: Boolean) {
        busy = value
        b.progress.visibility = if (value) View.VISIBLE else View.GONE
        b.progress.progress = 0
        if (value) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateControls()
    }

    private fun updateControls() {
        val signedIn = auth.isSignedIn()
        b.tvAccount.text = if (signedIn) "Signed in: ${store.userName ?: "OneDrive account"}" else "Not signed in"
        b.btnSignIn.visibility = if (signedIn) View.GONE else View.VISIBLE
        b.btnSignOut.visibility = if (signedIn) View.VISIBLE else View.GONE
        b.btnSignOut.isEnabled = !busy
        b.btnUpload.isEnabled = signedIn && !busy && folders.isNotEmpty()
        b.btnAddFolder.isEnabled = !busy
        b.btnCheck.isEnabled = signedIn && !busy
        b.etPath.isEnabled = !busy
        b.btnCancel.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun status(s: String) { b.tvStatus.text = s }

    private fun log(line: String) {
        logLines.addLast(line)
        while (logLines.size > 300) logLines.removeFirst()
        b.tvLog.text = logLines.joinToString("\n")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
