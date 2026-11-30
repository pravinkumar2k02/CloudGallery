package app.ptgallery.data.security

import app.ptgallery.crypto.RandomSource
import app.ptgallery.crypto.SecureRandomSource
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Small secrets sealed by the device key, one file each, in a directory excluded from
 * Android backup and device transfer. The file name is authenticated, so blobs cannot be
 * swapped between names.
 */
class SecretStore(
    private val directory: File,
    private val cipher: DeviceCipher,
    private val random: RandomSource = SecureRandomSource,
) {
    @Synchronized
    fun read(name: String): ByteArray? {
        val file = file(name)
        if (!file.exists()) return null
        return cipher.open(file.readBytes(), aad(name))
    }

    @Synchronized
    fun write(name: String, value: ByteArray) {
        writeAtomically(file(name), cipher.seal(value, aad(name)))
    }

    @Synchronized
    fun getOrCreate(name: String, size: Int): ByteArray = read(name) ?: random.nextBytes(size).also { write(name, it) }

    @Synchronized
    fun exists(name: String): Boolean = file(name).exists()

    @Synchronized
    fun delete(name: String) {
        file(name).delete()
    }

    private fun file(name: String): File {
        require(NAME.matches(name))
        return File(directory, "$name.sealed")
    }

    private fun aad(name: String) = "ptg/secret/v1/$name".toByteArray(Charsets.UTF_8)

    companion object {
        private val NAME = Regex("[a-z0-9_]{1,80}")

        fun writeAtomically(target: File, bytes: ByteArray) {
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, target.name + ".tmp")
            temp.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
