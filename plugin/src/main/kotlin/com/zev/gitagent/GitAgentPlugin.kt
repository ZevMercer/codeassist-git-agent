package com.zev.gitagent

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import dev.ide.platform.settings.*
import dev.ide.plugin.Plugin
import dev.ide.plugin.PluginRegistration
import dev.ide.plugin.action.*
import dev.ide.plugin.ui.Overlay
import dev.ide.plugin.ui.UiPlugin
import dev.ide.plugin.ui.UiRegistration
import java.util.concurrent.Executors

internal const val ID = "dev.zev.codeassist.git"
internal enum class Command(val label: String) {
    STATUS("Git Status"), COMMIT("Git Commit"), PUSH("Git Push"), PULL("Git Pull"), TOKEN("Token GitHub")
}
internal class Request(val command: Command, val project: String?, prefs: PreferenceReader) {
    val name = prefs.string("name", "").trim()
    val email = prefs.string("email", "").trim()
    val remote = prefs.string("remote", "origin").trim().ifEmpty { "origin" }
}

/** The installed SPI instantiates this single entry point once for both facets. */
class GitAgentPlugin : Plugin, UiPlugin {
    override val id = ID
    private val pending = mutableStateOf<Request?>(null)
    private val worker = Executors.newSingleThreadExecutor()
    @Synchronized private fun request(r: Request): String {
        if (worker.isShutdown || pending.value != null) return "Git Agent masih aktif. Tutup dialog sebelumnya."
        pending.value = r
        return "Git Agent · ${r.command.label}"
    }
    private val page = object : SettingsPage {
        override val id = ID
        override val title = "Git Agent"
        override val iconId = "sparkle"
        override val scope = SettingsScope.APPLICATION
        override fun controls() = listOf(
            SettingControl.Text("name", "Nama committer"),
            SettingControl.Text("email", "Email committer", "Gunakan alamat noreply GitHub bila perlu."),
            SettingControl.Text("remote", "Remote", "Nama remote GitHub HTTPS, bukan URL atau token.", default = "origin"),
            SettingControl.Action("manage", "Token GitHub", "Android Keystore · buka dari project aktif.", buttonLabel = "Kelola")
        )
        override fun onAction(key: String, values: PreferenceReader): String? =
            if (key == "manage") request(Request(Command.TOKEN,null,values)) else null
    }
    override fun register(reg: PluginRegistration) {
        reg.register(SETTINGS_PAGE_EP, page)
        val services = reg.appServices
        for (cmd in Command.values()) {
            if (cmd == Command.TOKEN) continue
            reg.register(UI_ACTION_EP, SimpleAction(
                id = "$ID.${cmd.name.lowercase()}", text = cmd.label,
                places = setOf(ActionPlaces.COMMAND_PALETTE, ActionPlaces.MORE_MENU), iconId = "sparkle"
            ) { ctx ->
                val project = ctx.projectRoot ?: return@SimpleAction ActionResult.message("Buka project dulu.")
                val prefs = services.getServiceOrNull(SETTINGS_ACCESS)?.reader(page)
                    ?: return@SimpleAction ActionResult.message("Pengaturan Git Agent tidak tersedia.")
                ActionResult.message(request(Request(cmd,project,prefs)))
            })
        }
    }
    override fun contribute(ui: UiRegistration) {
        ui.overlay(Overlay("$ID.dialog") { ctx ->
            val r = pending.value
            if (r != null) {
                val context = LocalContext.current
                val root = ctx.projectPath
                DisposableEffect(r,root,context) {
                    val dialogs = Prompts(context,worker) { if (pending.value === r) pending.value = null }
                    dialogs.begin(r,root)
                    onDispose {
                        dialogs.close()
                        if (pending.value === r) pending.value = null
                    }
                }
            }
        })
    }
    override fun dispose() {
        pending.value = null
        worker.shutdown()
    }
}
