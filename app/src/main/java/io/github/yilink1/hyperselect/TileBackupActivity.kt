package io.github.yilink1.hyperselect

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TileBackupActivity : AppCompatActivity() {

    private lateinit var adapter: TileBackupAdapter

    private val exportFileLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            val backups = TileBackupStore.loadBackups(this)
            val json = TileBackupStore.exportToJson(backups)
            val success = runCatching {
                val stream = runCatching { contentResolver.openOutputStream(uri, "wt") }.getOrNull()
                    ?: contentResolver.openOutputStream(uri)
                stream?.use { os ->
                    os.write(json.toByteArray(Charsets.UTF_8))
                    true
                } == true
            }.getOrDefault(false)
            if (success) {
                Toast.makeText(this, R.string.toast_export_success, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, R.string.toast_export_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val importFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val json = runCatching {
                contentResolver.openInputStream(uri)?.use { inputStream ->
                    inputStream.bufferedReader(Charsets.UTF_8).readText()
                }
            }.getOrNull()
            val imported = json?.let { TileBackupStore.importFromJson(it) }
            if (imported.isNullOrEmpty()) {
                Toast.makeText(this, R.string.toast_import_invalid, Toast.LENGTH_SHORT).show()
            } else {
                val count = TileBackupStore.mergeBackups(this, imported)
                if (count > 0) {
                    refresh()
                    Toast.makeText(this, getString(R.string.toast_import_success, count), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, R.string.toast_import_all_exists, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupHyperEdgeToEdge()
        setContentView(R.layout.activity_tile_backup)

        val root = findViewById<View>(R.id.backupRoot)
        val rvBackups = findViewById<RecyclerView>(R.id.rvBackups)

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.hyperSystemAndCutoutInsets()
            view.setPadding(bars.left, bars.top, bars.right, 0)
            rvBackups.setPadding(
                rvBackups.paddingLeft,
                rvBackups.paddingTop,
                rvBackups.paddingRight,
                dp(24) + bars.bottom
            )
            insets
        }

        findViewById<ImageView>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<ImageView>(R.id.btnAdd).setOnClickListener { showSaveDialog() }
        findViewById<ImageView>(R.id.btnMore).setOnClickListener { v ->
            showPopupMenu(
                v,
                listOf(
                    Pair(getString(R.string.action_export)) {
                        exportAllSnapshots()
                    },
                    Pair(getString(R.string.action_import)) {
                        importFileLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
                    }
                )
            )
        }

        adapter = TileBackupAdapter(
            currentTiles = null,
            systemTilesAvailable = false,
            backups = TileBackupStore.loadBackups(this),
            onOpenCurrent = { openDetail(null) },
            onOpen = { openDetail(it.id) },
            onLongPress = { item, v, touchX -> showItemMenu(item, v, touchX) }
        )
        rvBackups.apply {
            layoutManager = LinearLayoutManager(this@TileBackupActivity)
            adapter = this@TileBackupActivity.adapter
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val current = TileBackupActions.readVerifiedCurrentTiles(this)
        adapter.update(current ?: RuleStore.loadQsTiles(this), current != null, TileBackupStore.loadBackups(this))
    }

    private fun openDetail(id: String?) {
        startActivity(Intent(this, TileBackupDetailActivity::class.java).apply {
            if (id != null) putExtra(TileBackupDetailActivity.EXTRA_ID, id)
        })
    }

    private fun showItemMenu(item: TileBackupItem, anchor: View, touchX: Float) {
        showPopupMenuItems(
            anchor,
            listOf(
                PopupMenuItem(getString(R.string.action_rename)) {
                    TileBackupActions.rename(this, item) { refresh() }
                },
                PopupMenuItem(getString(R.string.action_copy)) {
                    TileBackupActions.copy(this, item)
                },
                PopupMenuItem(getString(R.string.action_delete)) {
                    TileBackupActions.confirmDelete(this, item) { refresh() }
                }
            ),
            touchX = touchX
        )
    }

    private fun defaultSnapshotName() =
        getString(R.string.snapshot_default_name, SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date()))

    private fun showSaveDialog() {
        val tiles = TileBackupActions.readVerifiedCurrentTiles(this)
        if (tiles == null) {
            Toast.makeText(this, R.string.tile_layout_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        if (!TileSettings.hasTiles(tiles)) {
            Toast.makeText(this, R.string.tile_snapshot_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val fallback = defaultSnapshotName()
        TileBackupActions.inputDialog(this, R.string.dialog_save_snapshot_title, fallback) { input ->
            saveSnapshot(input.ifEmpty { fallback }, tiles)
        }
    }

    private fun exportAllSnapshots() {
        val backups = TileBackupStore.loadBackups(this)
        if (backups.isEmpty()) {
            Toast.makeText(this, R.string.toast_export_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val dateStr = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
        exportFileLauncher.launch("HyperSelect_Tiles_$dateStr.json")
    }

    private fun saveSnapshot(name: String, tiles: String) {
        TileBackupStore.addBackup(this, TileBackupItem(
            name = name, tiles = tiles
        ))
        refresh()
        Toast.makeText(this, R.string.toast_snapshot_saved, Toast.LENGTH_SHORT).show()
    }
}
