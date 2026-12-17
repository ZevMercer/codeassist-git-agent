package com.zev.gitagent

import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ProgressBar
import java.util.concurrent.ExecutorService

/** One overlay request. No disk/network work runs on the main thread. */
internal class Prompts(private val context: Context, private val worker: ExecutorService,
                       private val done: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
    @Volatile private var closed = false
    fun close() { closed = true; dialog?.dismiss(); dialog = null }

    private fun show(builder: AlertDialog.Builder, secure: Boolean = false) {
        if (closed) return
        dialog?.dismiss()
        val d = builder.setOnCancelListener { done() }.create()
        dialog = d
        if (secure) d.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        try {
            d.show()
            d.getButton(AlertDialog.BUTTON_POSITIVE)?.filterTouchesWhenObscured = true
        } catch (_: WindowManager.BadTokenException) { done() }
    }
    private fun box(title: String) = AlertDialog.Builder(context).setTitle(title)
    private fun result(message: String) {
        show(box("Git Agent").setMessage(message).setPositiveButton("OK") { _,_ -> done() })
    }
    private fun <T> work(title: String, task: () -> T, success: (T) -> Unit) {
        if (closed || worker.isShutdown) return
        show(box(title).setView(ProgressBar(context)).setCancelable(false))
        worker.execute {
            // Never show exception text from JGit, HTTPS, config, or the keystore.
            try {
                val value = task()
                main.post { if (!closed) success(value) }
            } catch (e: Exception) {
                val reason = when (e) {
                    is Repo.Stop -> e.message ?: "Operasi dihentikan."
                    is org.eclipse.jgit.errors.TransportException -> "Push/pull gagal: " + Repo.safe(e) + ". Periksa URL, izin token, dan branch. Tidak ada yang diubah."
                    is java.security.GeneralSecurityException -> "Android Keystore tidak tersedia atau kunci tidak valid. Hapus lalu simpan ulang token."
                    is java.io.IOException -> "Gagal membaca/menulis. Periksa akses, ruang, dan status repo sebelum mencoba lagi."
                    is IllegalArgumentException -> "Input atau konfigurasi Git tidak valid."
                    else -> "Operasi gagal. Periksa konfigurasi, indeks, dan izin penyimpanan."
                }
                main.post { if (!closed) result("$title\n$reason") }
            } catch (_: LinkageError) {
                main.post { if (!closed) result("Versi library tidak cocok. Periksa versi CodeAssist dan plugin.") }
            }
        }
    }
    fun begin(r: Request, active: String?) {
        if (r.command == Command.TOKEN) { token(); return }
        val root = r.project
        if (root == null || root.trimEnd('/') != active?.trimEnd('/')) {
            result("Project aktif berubah. Buka kembali perintahnya."); return
        }
        when (r.command) {
            Command.STATUS, Command.COMMIT -> work(r.command.label, { Repo(root).use { it.view() } }) { v ->
                val rows = v.files.map { "${it.value}   ${it.key}" }
                val summary = "Branch: ${v.branch}\nM berubah · A baru · D dihapus · ! konflik\n" +
                    "Dikecualikan: ${v.blocked.size} (build/cache/path khusus)\n"
                when {
                    r.command == Command.STATUS -> result(summary + if (rows.isEmpty()) "Tidak ada perubahan yang bisa dipilih." else rows.joinToString("\n"))
                    v.conflicts.isNotEmpty() -> result("Konflik:\n"+v.conflicts.joinToString("\n"))
                    rows.isEmpty() -> result(summary+"Tidak ada file untuk di-commit.")
                    r.name.isEmpty() || r.email.isEmpty() -> result("Isi nama dan email di Settings → Git Agent.")
                    else -> choose(r,root,v,rows)
                }
            }
            Command.PUSH, Command.PULL -> work("Memeriksa tujuan…", { Repo(root).use { it.target(r.remote) } }) { target ->
                approve(r,root,target)
            }
        }
    }
    private fun choose(r: Request, root: String, v: Repo.View, rows: List<String>) {
        val paths = v.files.keys.toList()
        val flags = BooleanArray(paths.size)
        show(box("Git Commit · ${v.branch}").setMultiChoiceItems(rows.toTypedArray(),flags) { _,i,on -> flags[i]=on }
            .setNegativeButton("Batal") { _,_ -> done() }
            .setPositiveButton("Lanjut") { _,_ ->
                val chosen = paths.filterIndexed { i,_ -> flags[i] }
                if (chosen.isEmpty()) result("Batal: tidak ada file dipilih.")
                else message(r,root,v,chosen)
            })
    }
    private fun message(r: Request, root: String, v: Repo.View, files: List<String>) {
        val input = EditText(context).apply { hint = "Pesan commit"; isSaveEnabled=false; maxLines=4 }
        show(box("Commit · ${v.branch}").setMessage("${r.name} <${r.email}>\nVersi tersimpan di disk:\n" + files.joinToString("\n"))
            .setView(input).setNegativeButton("Batal") { _,_ -> done() }
            .setPositiveButton("Commit ${files.size} file") { _,_ ->
                val msg = input.text.toString().trim()
                if (msg.isEmpty()) result("Batal: pesan commit kosong.")
                else work("Git Commit", { Repo(root).use { it.commit(v,files,msg,r.name,r.email) } }, ::result)
            })
    }
    private fun approve(r: Request, root: String, target: Repo.Target) {
        val push = r.command == Command.PUSH
        val title = r.command.label
        val detail = if (push) "Kirim seluruh commit lokal yang belum ada di branch ini, tanpa force?"
                     else "Tarik fast-forward saja? Simpan dan tutup editor dulu. Jangan mengedit saat proses berlangsung."
        show(box(title).setMessage("$root\n${target.remote}: ${target.url}\n${target.view.branch} · ${target.view.head.name().take(10)}\n\n$detail")
            .setNegativeButton("Batal") { _,_ -> done() }
            .setPositiveButton("Ya, $title") { _,_ ->
                work(title, {
                    val secret = Vault(context).read()
                    try { Repo(root).use { it.sync(target,push,secret) } }
                    finally { secret.fill('\u0000') }
                }, ::result)
            })
    }
    private fun token() {
        val field = EditText(context).apply {
            hint = "Token baru"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveEnabled = false
            setSingleLine(true)
        }
        show(box("Token GitHub").setMessage("Hanya github.com. Gunakan token fine-grained untuk satu repo uji. Token lama tidak ditampilkan.")
            .setView(field).setNegativeButton("Batal") { _,_ -> done() }
            .setNeutralButton("Hapus") { _,_ ->
                work("Hapus token", { Vault(context).clear(); "Token lokal dihapus. Cabut juga di GitHub bila perlu." }, ::result)
            }
            .setPositiveButton("Simpan") { _,_ ->
                val data = CharArray(field.length()) { field.text[it] }
                field.text.clear()
                work("Simpan token", {
                    try { Vault(context).save(data); "Token tersimpan terenkripsi di CodeAssist." }
                    finally { data.fill('\u0000') }
                }, ::result)
            }, secure = true)
        dialog?.setOnDismissListener { field.text.clear() }
    }
}