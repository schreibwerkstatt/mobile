package ch.schreibwerkstatt.mobile.data.prefs

/** Ersatz für den Android-Keystore, den Robolectric nicht hat. */
class FakeTokenCipher(var broken: Boolean = false) : TokenCipher {
    override fun encrypt(plain: ByteArray): ByteArray = flip(plain)
    override fun decrypt(sealed: ByteArray): ByteArray = flip(sealed)
    private fun flip(b: ByteArray): ByteArray {
        check(!broken) { "Keystore defekt" }
        return ByteArray(b.size) { (b[it].toInt() xor 0x5A).toByte() }
    }
}
