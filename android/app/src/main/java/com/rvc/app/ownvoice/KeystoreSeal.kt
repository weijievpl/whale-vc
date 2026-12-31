/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 用系统钥匙库里的一把 AES-GCM 钥匙上锁：钥匙从不离开钥匙库，IV 由系统每次随机给。 */
internal class KeystoreSeal(private val alias: String = "whale_owner_voice") : Seal {
    private fun store(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun key(): SecretKey? = store().getKey(alias, null) as? SecretKey

    private fun newKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
        init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        generateKey()
    }

    override fun close(plain: ByteArray, label: ByteArray): Seal.Box {
        fun lock(key: SecretKey): Seal.Box = Cipher.getInstance(MODE).run {
            init(Cipher.ENCRYPT_MODE, key)
            updateAAD(label)
            Seal.Box(iv, doFinal(plain))
        }
        // 只有旧钥匙真的失效了才换新的：它锁的那份本来就打不开了。别的毛病原样抛出去，旧的那份还留着。
        val old = try {
            key()
        } catch (_: UnrecoverableKeyException) {
            null
        }
        if (old != null) {
            try {
                return lock(old)
            } catch (_: KeyPermanentlyInvalidatedException) {
                // 往下换新的
            }
        }
        forget()
        return lock(newKey())
    }

    override fun open(box: Seal.Box, label: ByteArray): ByteArray = Cipher.getInstance(MODE).run {
        init(Cipher.DECRYPT_MODE, checkNotNull(key()) { "钥匙不在了" }, GCMParameterSpec(TAG_BITS, box.iv))
        updateAAD(label)
        doFinal(box.sealed)
    }

    override fun forget() = store().deleteEntry(alias)

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val MODE = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
    }
}
