package dev.codex.hfutcampus

import android.content.Context
import android.provider.Settings
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File

/** Local personal-use binding. Stored outside Android backups and kept across app updates/logout. */
internal class HuiXinPersonalBinding(private val app: Context) {
    private val file = AtomicFile(File(app.noBackupFilesDir, "huixin-personal-account.json"))

    @Synchronized
    fun requireAccount(account: String) {
        require(account.isNotBlank())
        val device = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
        check(!device.isNullOrBlank()) { "无法确认本机标识" }
        val saved = try {
            JSONObject(file.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() })
        } catch (_: java.io.FileNotFoundException) {
            null
        }
        if (saved != null) {
            if (saved.opt("device") != device || saved.opt("account") != account)
                throw HuiXinPaymentChannel.AccountMismatch()
            return
        }
        val data = JSONObject().put("device", device).put("account", account).toString().toByteArray(Charsets.UTF_8)
        val output = file.startWrite()
        try {
            output.write(data)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }
}
