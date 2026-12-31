package me.rerere.rikkahub.listen

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class SavedAccount(val client: MusicApi, val peer: String, val auto: Boolean, val recent: String)

internal class ListenStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "listen-account"))
    private val alias = "huadeng.listen.account.v1"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    @Synchronized fun load(): SavedAccount? {
        if (!file.baseFile.exists()) return null
        val data = file.readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
        val saved = json(cipher.doFinal(data, 12, data.size - 12).decodeToString())
        val account = saved.obj("account")
        return SavedAccount(MusicApi(account.str("device"), account.str("cookie")), saved.str("peer"),
            saved.str("auto") == "true", saved.str("recent"))
    }

    @Synchronized fun save(api: MusicApi, peer: String, auto: Boolean, recent: String) {
        val text = buildJsonObject {
            put("account", json(api.credentials()))
            put("peer", peer)
            put("auto", auto)
            put("recent", recent)
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        require(cipher.iv.size == 12)
        val data = cipher.iv + cipher.doFinal(text.toString().toByteArray())
        val stream = file.startWrite()
        try {
            stream.write(data)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    @Synchronized fun clear() {
        file.delete()
        check(!file.baseFile.exists())
    }
}
