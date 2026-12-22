package xyz.nekobyte.nekobox.utils

import xyz.nekobyte.nekobox.ui.AutoBackupKeyLostException
import xyz.nekobyte.nekobox.ui.AutoBackupKeyWrap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A device key held in memory; null stands for one that is gone. */
internal class DeviceKeys : AutoBackupKeyWrap {
    var deviceKey: SecretKey? = null
    override fun wrap(alias: String, key: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
        deviceKey = KeyGenerator.getInstance("AES").generateKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deviceKey)
        cipher.updateAAD(aad)
        return cipher.iv to cipher.doFinal(key)
    }

    override fun unwrap(alias: String, iv: ByteArray, wrapped: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deviceKey ?: throw AutoBackupKeyLostException(null), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(wrapped)
    }

    override fun delete(alias: String) {
        deviceKey = null
    }
}
