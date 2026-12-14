package com.acdan.sat.controllers

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.acdan.sat.scripts.AuthStore
import com.koupper.container.app
import com.koupper.os.env
import com.koupper.providers.aws.dynamo.DynamoClient
import java.time.Instant
import java.util.UUID

@JsonIgnoreProperties(ignoreUnknown = true)
data class ProspectoRequest(
    val token: String = "",
    val email: String = "",
    val nombre: String = "",
    val despacho: String = "",
    val telefono: String = ""
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ProspectoFila(
    val email: String = "",
    val nombre: String = "",
    val despacho: String = "",
    val telefono: String = ""
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ProspectosBulkRequest(val token: String = "", val rows: List<ProspectoFila> = emptyList())

@JsonIgnoreProperties(ignoreUnknown = true)
data class ProspectoBajaRequest(val t: String = "")

/**
 * Prospectos de despacho.
 *
 * Un prospecto es un contacto comercial de ACDAN, no un contribuyente: no tiene
 * RFC ni contraseña del SAT. Al darlo de alta se le manda el correo de tarifas
 * una sola vez. Si se da de baja, queda marcado y no se le vuelve a escribir.
 *
 * Se guarda en la tabla de documentos bajo `prospecto#<correo>`: no hace falta
 * una tabla nueva y entra en la bitácora de envíos como cualquier correo.
 */
object ProspectoController {
    private fun esAdmin(token: String): Boolean {
        val c = runCatching { AuthStore.verificarJwt(token) }.getOrNull() ?: return false
        return c["rol"] == "ADMIN"
    }

    private fun db() = app.getInstance(DynamoClient::class)
    private fun tabla() = env("ACDAN_DOCS", required = false, default = "ACDAN_DOCS")
    private fun pk(email: String) = "prospecto#${email.trim().lowercase()}"
    private fun esEmail(e: String) = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$").matches(e.trim())

    private fun ligaBaja(token: String) =
        "https://pilli.acdanconsultores.com.mx/baja?t=$token"

    fun listar(req: ProspectoRequest): ControllerResponse {
        if (!esAdmin(req.token)) return ControllerResponse(401, """{"error":"SOLO_ADMIN"}""")
        val items = runCatching { db().scanItems(tabla()) }.getOrDefault(emptyList())
            .filter { it["tipo"]?.toString() == "prospecto" }
            .sortedByDescending { it["createdAt"]?.toString().orEmpty() }
        val json = items.joinToString(",", "[", "]") { Json.obj(it, max = 400) }
        return ControllerResponse(200, json)
    }

    /** Alta o actualización. Envía el correo si es nuevo o si nunca salió. */
    fun guardar(req: ProspectoRequest): ControllerResponse {
        if (!esAdmin(req.token)) return ControllerResponse(401, """{"error":"SOLO_ADMIN"}""")
        val email = req.email.trim().lowercase()
        if (!esEmail(email)) return ControllerResponse(400, """{"error":"EMAIL_INVALIDO"}""")

        val previo = runCatching { db().getItem(tabla(), "pk", pk(email)) }.getOrNull()
        if (previo != null && previo["baja"]?.toString() == "true") {
            return ControllerResponse(409, """{"error":"DADO_DE_BAJA"}""")
        }

        val yaEnviado = previo?.get("estado")?.toString() == "enviado"
        val ahora = Instant.now().toString()

        return guardarYEnviar(
            email = email,
            nombre = req.nombre.trim(),
            despacho = req.despacho.trim(),
            telefono = req.telefono.trim(),
            previo = previo,
            ahora = ahora,
            forzar = false
        )
    }

    private fun guardarYEnviar(
        email: String,
        nombre: String,
        despacho: String,
        telefono: String,
        previo: Map<String, Any>?,
        ahora: String,
        forzar: Boolean
    ): ControllerResponse {
        val tokenBaja = previo?.get("token")?.toString()?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val yaEnviado = previo?.get("estado")?.toString() == "enviado"
        val llamar = forzar || !yaEnviado

        var estado = if (yaEnviado) "enviado" else "pendiente"
        var error = ""

        if (llamar) {
            val ok = com.acdan.sat.scripts.ProspectoMail.enviar(email, nombre, ligaBaja(tokenBaja))
            estado = if (ok) "enviado" else "error"
            if (!ok) error = "No se pudo enviar el correo"
        }

        val fila = mutableMapOf<String, String>(
            "pk" to pk(email),
            "tipo" to "prospecto",
            "email" to email,
            "nombre" to nombre,
            "despacho" to despacho,
            "telefono" to telefono,
            "token" to tokenBaja,
            "baja" to "false",
            "estado" to estado,
            "error" to error,
            "createdAt" to (previo?.get("createdAt")?.toString() ?: ahora),
            "updatedAt" to ahora
        )
        if (estado == "enviado") fila["enviadoEn"] = ahora
        previo?.get("baja")?.toString()?.let { fila["baja"] = it }

        runCatching { db().insertItem(tabla(), fila) }
            .getOrElse { return ControllerResponse(500, """{"error":"ERROR_GUARDANDO"}""") }

        com.acdan.sat.scripts.Auditoria.registrar(
            quien = "admin",
            accion = "Prospecto guardado",
            detalle = "$email ${if (estado == "enviado") "· correo enviado" else "· error al enviar"}"
        )
        return ControllerResponse(200, Json.obj(mapOf("ok" to true, "email" to email, "estado" to estado)))
    }

    /** Alta en lote (desde Excel). Un error en una fila no tumba las demás. */
    fun bulk(req: ProspectosBulkRequest): ControllerResponse {
        if (!esAdmin(req.token)) return ControllerResponse(401, """{"error":"SOLO_ADMIN"}""")
        var enviados = 0
        val errores = mutableListOf<String>()
        val ahora = Instant.now().toString()

        req.rows.forEachIndexed { i, fila ->
            val email = fila.email.trim().lowercase()
            if (!esEmail(email)) {
                errores.add("Fila ${i + 2}: el correo «${fila.email}» no es válido")
                return@forEachIndexed
            }
            val previo = runCatching { db().getItem(tabla(), "pk", pk(email)) }.getOrNull()
            if (previo != null && previo["baja"]?.toString() == "true") {
                errores.add("Fila ${i + 2}: $email pidió la baja; no se le vuelve a escribir")
                return@forEachIndexed
            }
            val r = guardarYEnviar(
                email = email,
                nombre = fila.nombre.trim(),
                despacho = fila.despacho.trim(),
                telefono = fila.telefono.trim(),
                previo = previo,
                ahora = ahora,
                forzar = false
            )
            if (r.statusCode == 200) enviados++ else errores.add("Fila ${i + 2}: $email")
        }
        return ControllerResponse(200, Json.obj(mapOf(
            "ok" to true,
            "enviados" to enviados,
            "errores" to errores.size,
            "detalle" to errores
        )))
    }

    /** Reenvía el correo a un prospecto que ya existe. */
    fun reenviar(req: ProspectoRequest): ControllerResponse {
        if (!esAdmin(req.token)) return ControllerResponse(401, """{"error":"SOLO_ADMIN"}""")
        val email = req.email.trim().lowercase()
        val previo = runCatching { db().getItem(tabla(), "pk", pk(email)) }.getOrNull()
            ?: return ControllerResponse(404, """{"error":"PROSPECTO_NO_ENCONTRADO"}""")
        if (previo["baja"]?.toString() == "true") {
            return ControllerResponse(409, """{"error":"DADO_DE_BAJA"}""")
        }
        return guardarYEnviar(
            email = email,
            nombre = previo["nombre"]?.toString().orEmpty(),
            despacho = previo["despacho"]?.toString().orEmpty(),
            telefono = previo["telefono"]?.toString().orEmpty(),
            previo = previo,
            ahora = Instant.now().toString(),
            forzar = true
        )
    }

    /** Baja desde la liga del correo. No pide sesión: el token es el secreto. */
    fun baja(req: ProspectoBajaRequest): ControllerResponse {
        val t = req.t.trim()
        if (t.isBlank()) return ControllerResponse(400, """{"error":"TOKEN_REQUERIDO"}""")
        val item = runCatching { db().scanItems(tabla()) }.getOrDefault(emptyList())
            .firstOrNull { it["tipo"]?.toString() == "prospecto" && it["token"]?.toString() == t }
            ?: return ControllerResponse(404, """{"error":"TOKEN_INVALIDO"}""")
        val fila = item.mapValues { it.value.toString() }.toMutableMap()
        fila["baja"] = "true"
        fila["updatedAt"] = Instant.now().toString()
        runCatching { db().insertItem(tabla(), fila) }
            .getOrElse { return ControllerResponse(500, """{"error":"ERROR_GUARDANDO"}""") }
        return ControllerResponse(200, """{"ok":true,"mensaje":"Quedaste dado de baja. No volverás a recibir correos."}""")
    }
}
