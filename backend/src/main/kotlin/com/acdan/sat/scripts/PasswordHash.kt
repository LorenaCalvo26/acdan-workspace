package com.acdan.sat.scripts

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Derivación de contraseñas.
 *
 * Usa **PBKDF2-HMAC-SHA256 con 600,000 iteraciones** (recomendación actual de
 * OWASP). Antes se calculaba un solo SHA-256 con sal, que se resuelve miles de
 * millones de veces por segundo en una tarjeta gráfica: si la base se filtraba,
 * las contraseñas cortas caían rápido.
 *
 * Se conserva la forma en que se guarda (`derivado:salt`) para no tocar la
 * estructura de la base ni el resto del código: solo cambia cómo se calcula.
 * Las contraseñas del método anterior siguen sirviendo y se migran solas al
 * iniciar sesión.
 */
object PasswordHash {
    const val ITERACIONES = 600_000
    private const val LARGO_HASH_BITS = 256

    private val rnd = SecureRandom()

    /** Sal legible para guardar en el mismo formato de siempre. */
    fun nuevaSal(): String {
        val bytes = ByteArray(16).also { rnd.nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** PBKDF2 sobre la sal indicada, en base64. Es lo que se guarda. */
    fun derivar(clave: String, sal: String): String {
        val spec = PBEKeySpec(clave.toCharArray(), sal.toByteArray(Charsets.UTF_8), ITERACIONES, LARGO_HASH_BITS)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return Base64.getEncoder().encodeToString(bytes)
    }

    /** Método anterior. Solo se usa para validar lo que aún no se ha migrado. */
    fun legado(clave: String, sal: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest((clave + sal).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun igual(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /**
     * Verifica una contraseña contra el valor guardado.
     *
     * Acepta el cálculo nuevo y el anterior: si el guardado es un SHA-256 de 64
     * caracteres hexadecimales, se compara con el método viejo.
     */
    fun verificar(clave: String, guardado: String, sal: String): Boolean {
        if (guardado.isBlank() || sal.isBlank()) return false

        // El cálculo nuevo nunca debe tumbar un inicio de sesión: si falla por
        // lo que sea, se sigue con el método anterior.
        val nuevo = runCatching { derivar(clave, sal) }.getOrNull()
        if (nuevo != null && igual(nuevo, guardado)) return true

        // 64 hex = formato anterior.
        if (guardado.length == 64 && guardado.all { it.isDigit() || it in 'a'..'f' }) {
            return runCatching { igual(legado(clave, sal), guardado) }.getOrDefault(false)
        }
        return false
    }
}
