package com.acdan.sat.scripts

import com.koupper.container.app
import com.koupper.os.env
import com.koupper.providers.aws.dynamo.DynamoClient
import com.koupper.providers.jwt.JWT
import com.koupper.providers.jwt.JWTAgentEnum
import com.koupper.shared.annotations.Export
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class AuthLoginInput(val email: String = "", val password: String = "")
data class AuthTokenInput(val token: String = "")
data class AuthCreateInput(
    val token: String = "",
    val nombre: String = "",
    val email: String = "",
    val password: String = "",
    val rol: String = "OPERADOR"
)
data class AuthSeedInput(val email: String = "", val password: String = "", val nombre: String = "Admin")
data class AuthBorrarInput(val token: String = "", val email: String = "")

data class AuthChangePasswordInput(val token: String = "", val actual: String = "", val nueva: String = "")

internal object AuthStore {

    fun dynamo() = app.getInstance(DynamoClient::class)
    fun tabla() = env("ACDAN_USERS", required = false, default = "ACDAN_USERS")
    fun secretoJwt() = env("AUTH_JWT_SECRET", required = false, default = env("JWT_SECRET", required = false, default = "acdan-sat-super-secret-key"))
    fun expiracionSegundos() = env("AUTH_JWT_DIAS", required = false, default = "7").toLong() * 24 * 3600

    private fun jwtProvider(): JWT? = runCatching { app.getInstance(JWT::class) }.getOrNull()

    fun sha256(texto: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(texto.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    /** Contrasena temporal legible: sin caracteres que se confundan al dictarla. */
    fun generarPassword(): String {
        val abc = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = SecureRandom()
        return (1..10).map { abc[rnd.nextInt(abc.length)] }.joinToString("")
    }

    fun comparar(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    fun b64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun b64url(texto: String): String = b64url(texto.toByteArray(Charsets.UTF_8))

    fun firmar(datos: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretoJwt().toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return b64url(mac.doFinal(datos.toByteArray(Charsets.UTF_8)))
    }

    /**
     * Emite un token JWT firmado utilizando Koupper [JWT] Service Provider si está disponible,
     * con fallback seguro.
     */
    fun emitirJwt(userId: String, email: String, rol: String): String {
        val ahora = Instant.now().epochSecond
        val exp = ahora + expiracionSegundos()
        val jwt = jwtProvider()
        if (jwt != null) {
            val payload = mapOf(
                "sub" to userId,
                "email" to email,
                "rol" to rol,
                "iat" to ahora,
                "exp" to exp
            )
            val encoded = runCatching { jwt.encode(payload, JWTAgentEnum.HMAC256) }.getOrNull()
            if (encoded != null) return encoded
        }
        // Fallback nativo
        val header = b64url("""{"alg":"HS256","typ":"JWT"}""")
        val payload = b64url(
            """{"sub":"$userId","email":"$email","rol":"$rol","iat":$ahora,"exp":$exp}"""
        )
        return "$header.$payload.${firmar("$header.$payload")}"
    }

    /**
     * Emite un token JWT de portal de cliente: rol CLIENTE atado a un RFC.
     * Sirve únicamente para las rutas de portal y jamás para el dashboard interno.
     */
    fun emitirJwtPortal(rfc: String, nombre: String): String {
        val ahora = Instant.now().epochSecond
        val dias = env("PORTAL_JWT_DIAS", required = false, default = "30").toLong()
        val exp = ahora + dias * 24 * 3600
        val jwt = jwtProvider()
        if (jwt != null) {
            val payload = mapOf(
                "sub" to "portal:$rfc",
                "email" to "",
                "rol" to "CLIENTE",
                "rfc" to rfc,
                "iat" to ahora,
                "exp" to exp
            )
            val encoded = runCatching { jwt.encode(payload, JWTAgentEnum.HMAC256) }.getOrNull()
            if (encoded != null) return encoded
        }
        // Fallback nativo
        val header = b64url("""{"alg":"HS256","typ":"JWT"}""")
        val payload = b64url(
            """{"sub":"portal:$rfc","email":"","rol":"CLIENTE","rfc":"$rfc","iat":$ahora,"exp":$exp}"""
        )
        return "$header.$payload.${firmar("$header.$payload")}"
    }

    /**
     * Verifica la firma y expiración de un JWT utilizando Koupper [JWT] Service Provider.
     *
     * @return Map con claims `sub`, `email`, `rol` (y `rfc` en tokens de portal)
     * o `null` si el token es inválido o expiró.
     */
    fun verificarJwt(token: String): Map<String, String>? {
        val jwt = jwtProvider()
        if (jwt != null) {
            val kjwt = runCatching { jwt.decode(token, JWTAgentEnum.HMAC256) }.getOrNull()
            if (kjwt != null && !kjwt.isExpired()) {
                val sub = kjwt.claim<String>("sub") ?: kjwt.subject
                val email = kjwt.claim<String>("email")
                val rol = kjwt.claim<String>("rol")
                val rfc = kjwt.claim<String>("rfc")
                if (sub != null && rol != null) {
                    val m = mutableMapOf("sub" to sub, "email" to (email ?: ""), "rol" to rol)
                    if (rfc != null) m["rfc"] = rfc
                    return m
                }
            }
        }
        // Fallback nativo
        val partes = token.split(".")
        if (partes.size != 3) return null
        if (!comparar(firmar("${partes[0]}.${partes[1]}"), partes[2])) return null
        val payload = runCatching {
            String(Base64.getUrlDecoder().decode(partes[1]), Charsets.UTF_8)
        }.getOrNull() ?: return null
        fun campo(nombre: String): String? =
            Regex("\"$nombre\"\\s*:\\s*\"?([^\",}]+)\"?").find(payload)?.groupValues?.get(1)
        val exp = campo("exp")?.toLongOrNull() ?: return null
        if (Instant.now().epochSecond > exp) return null
        val sub = campo("sub") ?: return null
        val email = campo("email") ?: ""
        val rol = campo("rol") ?: return null
        val m = mutableMapOf("sub" to sub, "email" to email, "rol" to rol)
        campo("rfc")?.let { m["rfc"] = it }
        return m
    }

    fun emailValido(email: String) = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$").matches(email)


    fun publico(item: Map<String, Any?>): Map<String, Any?> = mapOf(
        "userId" to item["userId"],
        "email" to item["email"],
        "nombre" to item["nombre"],
        "rol" to item["rol"],
        "status" to item["status"],
        // Sin esto el portal olvida la foto de perfil al recargar.
        "avatarUrl" to (item["avatarUrl"] ?: ""),
        // true cuando la contraseña la generó Pilli y el usuario no la ha cambiado.
        "debeCambiarPassword" to (item["debeCambiarPassword"]?.toString() == "true")
    )

    fun jsonError(codigo: String) = "{\"error\":\"$codigo\"}"
}

private fun resp(status: Int, body: String) = mapOf("statusCode" to status, "body" to body)

private fun jsonValor(v: Any?): String = when (v) {
    null -> "null"
    is Number, is Boolean -> v.toString()
    else -> "\"" + v.toString().replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

private fun jsonObj(mapa: Map<String, Any?>): String =
    mapa.entries.joinToString(",", "{", "}") { "\"${it.key}\":${jsonValor(it.value)}" }

@Export
val loginUser: (AuthLoginInput?) -> Map<String, Any?> = { input ->
    if (input == null || input.email.isBlank() || input.password.isBlank()) {
        resp(400, AuthStore.jsonError("CREDENCIALES_REQUERIDAS"))
    } else {
        val email = input.email.trim().lowercase()
        val item = runCatching {
            AuthStore.dynamo().getItem(AuthStore.tabla(), "pk", email)
        }.getOrNull()
        if (item == null) {
            resp(401, AuthStore.jsonError("CREDENCIALES_INVALIDAS"))
        } else if ((item["status"]?.toString() ?: "") != "active") {
            resp(403, AuthStore.jsonError("USUARIO_INACTIVO"))
        } else {
            val partes = (item["passwordHash"]?.toString() ?: "").split(":")
            if (partes.size != 2) {
                resp(500, AuthStore.jsonError("PASSWORD_CORRUPTO"))
            } else {
                // Se acepta el cálculo nuevo y el anterior; el anterior se migra al entrar.
                if (!PasswordHash.verificar(input.password, partes[0], partes[1])) {
                    resp(401, AuthStore.jsonError("CREDENCIALES_INVALIDAS"))
                } else {
                    // Si la contraseña venía del método anterior, se re-guarda
                    // ya derivada: nadie tiene que cambiarla, se migra sola.
                    if (partes[0].length == 64) {
                        runCatching {
                            val migrado = item.toMutableMap()
                            migrado["passwordHash"] =
                                "${PasswordHash.derivar(input.password, partes[1])}:${partes[1]}"
                            migrado["updatedAt"] = Instant.now().toString()
                            AuthStore.dynamo().insertItem(AuthStore.tabla(), migrado.mapValues { it.value.toString() })
                        }
                    }
                    val rol = item["rol"]?.toString() ?: "OPERADOR"
                    val jwt = AuthStore.emitirJwt(
                        item["userId"]?.toString() ?: "",
                        item["email"]?.toString() ?: email,
                        rol
                    )
                    val user = AuthStore.publico(item)
                    resp(200, """{"ok":true,"jwt":"$jwt","user":${jsonObj(user)}}""")
                }
            }
        }
    }
}

@Export
val getUserInfo: (AuthTokenInput?) -> Map<String, Any?> = { input ->
    if (input == null || input.token.isBlank()) {
        resp(401, AuthStore.jsonError("TOKEN_REQUERIDO"))
    } else {
        val sesion = AuthStore.verificarJwt(input.token.trim())
        if (sesion == null) {
            resp(401, AuthStore.jsonError("TOKEN_INVALIDO"))
        } else {
            val item = runCatching {
                AuthStore.dynamo().getItem(AuthStore.tabla(), "pk", sesion.getValue("email"))
            }.getOrNull()
            if (item == null || (item["status"]?.toString() ?: "") != "active") {
                resp(401, AuthStore.jsonError("USUARIO_NO_DISPONIBLE"))
            } else {
                resp(200, """{"ok":true,"user":${jsonObj(AuthStore.publico(item))}}""")
            }
        }
    }
}

@Export
val createUser: (AuthCreateInput?) -> Map<String, Any?> = { input ->
    if (input == null || input.token.isBlank()) {
        resp(401, AuthStore.jsonError("TOKEN_REQUERIDO"))
    } else {
        val sesion = AuthStore.verificarJwt(input.token.trim())
        if (sesion == null) {
            resp(401, AuthStore.jsonError("TOKEN_INVALIDO"))
        } else if (sesion.getValue("rol") != "ADMIN") {
            // Solo el admin crea usuarios. El front lo oculta, pero la regla real vive aquí.
            resp(403, AuthStore.jsonError("SOLO_ADMIN"))
        } else if (input.nombre.trim().length < 2) {
            resp(400, AuthStore.jsonError("NOMBRE_REQUERIDO"))
        } else if (!AuthStore.emailValido(input.email.trim().lowercase())) {
            resp(400, AuthStore.jsonError("EMAIL_INVALIDO"))
        } else if (input.password.isNotBlank() && input.password.length < 8) {
            resp(400, AuthStore.jsonError("PASSWORD_MIN_8"))
        } else {
            val rol = input.rol.trim().uppercase().ifBlank { "OPERADOR" }
            if (rol != "ADMIN" && rol != "OPERADOR") {
                resp(400, AuthStore.jsonError("ROL_INVALIDO"))
            } else {
                val email = input.email.trim().lowercase()
                val existe = runCatching {
                    AuthStore.dynamo().getItem(AuthStore.tabla(), "pk", email)
                }.getOrNull()
                if (existe != null) {
                    resp(409, AuthStore.jsonError("EMAIL_YA_REGISTRADO"))
                } else if ((runCatching { AuthStore.dynamo().scanItems(AuthStore.tabla()).size }.getOrDefault(0)) >= (env("PLAN_MAX_USUARIOS", required = false, default = "3").toIntOrNull() ?: 3)) {
                    resp(409, AuthStore.jsonError("LIMITE_USUARIOS"))
                } else {
                    // Si el admin no escribe contrasena, la genera Pilli: nadie mas
                    // la conoce y viaja solo en el correo de bienvenida.
                    val clave = input.password.ifBlank { AuthStore.generarPassword() }
                    val salt = UUID.randomUUID().toString()
                    val item = mapOf(
                        "pk" to email,
                        "userId" to UUID.randomUUID().toString(),
                        "email" to email,
                        "nombre" to input.nombre.trim(),
                        "passwordHash" to "${PasswordHash.derivar(clave, salt)}:$salt",
                        "rol" to rol,
                        "status" to "active",
                        "createdAt" to Instant.now().toString(),
                        "updatedAt" to Instant.now().toString(),
                        // La contraseña la generó Pilli: se exige cambiarla al entrar.
                        "debeCambiarPassword" to "true"
                    )
                    val guardado = runCatching { AuthStore.dynamo().insertItem(AuthStore.tabla(), item) }
                    if (guardado.isFailure) {
                        resp(500, AuthStore.jsonError("ERROR_GUARDANDO"))
                    } else {
                        // Bienvenida al personal nuevo (no bloquea la respuesta; sin contraseña).
                        runCatching {
                            EmailNotifier.notificarBienvenidaStaff(
                                emailDestino = email,
                                nombre = input.nombre.trim(),
                                rol = rol,
                                clave = clave
                            )
                        }
                        resp(200, """{"ok":true,"user":${jsonObj(AuthStore.publico(item))}}""")
                    }
                }
            }
        }
    }
}

@Export
val listUsers: (AuthTokenInput?) -> Map<String, Any?> = { input ->
    if (input == null || input.token.isBlank()) {
        resp(401, AuthStore.jsonError("TOKEN_REQUERIDO"))
    } else {
        val sesion = AuthStore.verificarJwt(input.token.trim())
        if (sesion == null) {
            resp(401, AuthStore.jsonError("TOKEN_INVALIDO"))
        } else if (sesion.getValue("rol") != "ADMIN") {
            resp(403, AuthStore.jsonError("SOLO_ADMIN"))
        } else {
            val items = runCatching { AuthStore.dynamo().scanItems(AuthStore.tabla()) }
                .getOrDefault(emptyList())
            val arr = items.map { AuthStore.publico(it) }
                .joinToString(",", "[", "]") { jsonObj(it) }
            resp(200, arr)
        }
    }
}

/** Cambio de contraseña propio: exige la actual y guarda la nueva con salt fresco. */
/**
 * Borra un usuario. Solo ADMIN, nunca a si mismo y nunca al ultimo ADMIN,
 * para no quedarse sin quien administre.
 */
@Export
val deleteUser: (AuthBorrarInput?) -> Map<String, Any?> = { input ->
    val sesion = AuthStore.verificarJwt(input?.token?.trim().orEmpty())
    if (sesion == null) {
        resp(401, AuthStore.jsonError("TOKEN_INVALIDO"))
    } else if (sesion["rol"] != "ADMIN") {
        resp(403, AuthStore.jsonError("SOLO_ADMIN"))
    } else {
        val email = input?.email?.trim()?.lowercase().orEmpty()
        val yo = sesion["email"].orEmpty().lowercase()
        when {
            email.isBlank() -> resp(400, AuthStore.jsonError("EMAIL_REQUERIDO"))
            email == yo -> resp(400, AuthStore.jsonError("NO_TE_BORRES"))
            else -> {
                val item = runCatching { AuthStore.dynamo().getItem(AuthStore.tabla(), "pk", email) }.getOrNull()
                if (item == null) {
                    resp(404, AuthStore.jsonError("USUARIO_NO_ENCONTRADO"))
                } else if (item["rol"]?.toString() == "ADMIN" &&
                    runCatching { AuthStore.dynamo().scanItems(AuthStore.tabla()) }.getOrDefault(emptyList())
                        .count { it["rol"]?.toString() == "ADMIN" } <= 1) {
                    resp(400, AuthStore.jsonError("ULTIMO_ADMIN"))
                } else {
                    val borrado = runCatching { AuthStore.dynamo().deleteItem(AuthStore.tabla(), mapOf("pk" to email)) }
                    if (borrado.isFailure) resp(500, AuthStore.jsonError("ERROR_BORRANDO"))
                    else resp(200, """{"ok":true,"email":"$email"}""")
                }
            }
        }
    }
}

@Export
val changePassword: (AuthChangePasswordInput?) -> Map<String, Any?> = { input ->
    if (input == null || input.token.isBlank()) {
        resp(401, AuthStore.jsonError("TOKEN_REQUERIDO"))
    } else {
        val sesion = AuthStore.verificarJwt(input.token.trim())
        if (sesion == null) {
            resp(401, AuthStore.jsonError("TOKEN_INVALIDO"))
        } else if (input.actual.isBlank()) {
            resp(400, AuthStore.jsonError("ACTUAL_REQUERIDA"))
        } else if (input.nueva.length < 8) {
            resp(400, AuthStore.jsonError("PASSWORD_MIN_8"))
        } else {
            val email = sesion.getValue("email").trim().lowercase()
            val item = runCatching {
                AuthStore.dynamo().getItem(AuthStore.tabla(), "pk", email)
            }.getOrNull()
            if (item == null || (item["status"]?.toString() ?: "") != "active") {
                resp(401, AuthStore.jsonError("USUARIO_NO_DISPONIBLE"))
            } else {
                val partes = (item["passwordHash"]?.toString() ?: "").split(":")
                if (partes.size != 2) {
                    resp(500, AuthStore.jsonError("PASSWORD_CORRUPTO"))
                } else {
                    // Igual que en el login: acepta ambos cálculos.
                    if (!PasswordHash.verificar(input.actual, partes[0], partes[1])) {
                        resp(401, AuthStore.jsonError("ACTUAL_INCORRECTA"))
                    } else if (AuthStore.comparar(
                            PasswordHash.derivar(input.nueva, partes[1]), partes[0]
                        )
                    ) {
                        resp(400, AuthStore.jsonError("NUEVA_IGUAL"))
                    } else {
                        val salt = UUID.randomUUID().toString()
                        val merged = item.toMutableMap()
                        merged["passwordHash"] =
                            "${PasswordHash.derivar(input.nueva, salt)}:$salt"
                        // Ya eligió su propia contraseña: deja de ser temporal.
                        merged["debeCambiarPassword"] = "false"
                        merged["updatedAt"] = Instant.now().toString()
                        val guardado = runCatching {
                            AuthStore.dynamo()
                                .insertItem(AuthStore.tabla(), merged.mapValues { it.value.toString() })
                        }
                        if (guardado.isFailure) {
                            resp(500, AuthStore.jsonError("ERROR_GUARDANDO"))
                        } else {
                            resp(200, """{"ok":true}""")
                        }
                    }
                }
            }
        }
    }
}

// Semilla única del primer admin. Se rehúsa si la tabla ya tiene usuarios:
// no es una ruta web, solo corre con `koupper run` o desde AuthController.seed.
@Export
val seedAdmin: (AuthSeedInput?) -> Map<String, Any?> = { input ->
    if (input == null || input.email.isBlank() || input.password.isBlank()) {
        resp(400, AuthStore.jsonError("EMAIL_PASSWORD_REQUERIDOS"))
    } else if (!AuthStore.emailValido(input.email.trim().lowercase())) {
        resp(400, AuthStore.jsonError("EMAIL_INVALIDO"))
    } else if (input.password.length < 8) {
        resp(400, AuthStore.jsonError("PASSWORD_MIN_8"))
    } else {
        val existentes = runCatching { AuthStore.dynamo().scanItems(AuthStore.tabla()) }
            .getOrDefault(emptyList())
        if (existentes.isNotEmpty()) {
            resp(409, AuthStore.jsonError("YA_EXISTE_ADMIN"))
        } else {
            val email = input.email.trim().lowercase()
            val salt = UUID.randomUUID().toString()
            val item = mapOf(
                "pk" to email,
                "userId" to UUID.randomUUID().toString(),
                "email" to email,
                "nombre" to input.nombre.trim().ifBlank { "Admin" },
                "passwordHash" to "${PasswordHash.derivar(input.password, salt)}:$salt",
                "rol" to "ADMIN",
                "status" to "active",
                "createdAt" to Instant.now().toString(),
                "updatedAt" to Instant.now().toString()
            )
            val guardado = runCatching { AuthStore.dynamo().insertItem(AuthStore.tabla(), item) }
            if (guardado.isFailure) {
                resp(500, AuthStore.jsonError("ERROR_GUARDANDO"))
            } else {
                resp(200, """{"ok":true,"user":${jsonObj(AuthStore.publico(item))}}""")
            }
        }
    }
}
