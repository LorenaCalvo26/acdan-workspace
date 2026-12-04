package com.acdan.sat.controllers

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.acdan.sat.scripts.AuthStore
import com.koupper.container.app
import com.koupper.os.env
import com.koupper.providers.aws.dynamo.DynamoClient
import java.time.Instant
import java.time.temporal.ChronoUnit

@JsonIgnoreProperties(ignoreUnknown = true)
data class EnviosRequest(val token: String = "", val dias: Int = 7)

/**
 * Bitácora de correos: qué salió, a quién y con qué resultado.
 *
 * El staff la usa para responder "¿le llegó el correo?" sin adivinar. Se
 * consulta por rango de días, lo más reciente primero.
 */
object EnvioController {
    private fun esAdmin(token: String): Boolean {
        val c = runCatching { AuthStore.verificarJwt(token) }.getOrNull() ?: return false
        return c["rol"] == "ADMIN"
    }

    private fun db() = app.getInstance(DynamoClient::class)
    private fun tabla() = env("ACDAN_DOCS", required = false, default = "ACDAN_DOCS")

    fun listar(req: EnviosRequest): ControllerResponse {
        if (!esAdmin(req.token)) return ControllerResponse(401, """{"error":"SOLO_ADMIN"}""")

        val dias = req.dias.coerceIn(1, 90)
        val desde = Instant.now().minus(dias.toLong(), ChronoUnit.DAYS)

        // Se ordena sobre la fila cruda (fecha como texto ISO) y luego se
        // arma la respuesta: así no se mezclan tipos en el comparador.
        val filas = runCatching { db().scanItems(tabla()) }.getOrDefault(emptyList())
            .filter { it["tipo"]?.toString() == "envio" }
            .filter { fila ->
                val f = fila["createdAt"]?.toString() ?: return@filter false
                val instante = runCatching { Instant.parse(f) }.getOrNull() ?: return@filter false
                instante.isAfter(desde)
            }
            .sortedByDescending { it["createdAt"]?.toString().orEmpty() }
            .take(300)
            .map { fila ->
                mapOf<String, Any>(
                    "fecha" to fila["createdAt"]?.toString().orEmpty(),
                    "tipo" to fila["correo"]?.toString().orEmpty(),
                    "para" to fila["para"]?.toString().orEmpty(),
                    "asunto" to fila["asunto"]?.toString().orEmpty(),
                    "rfc" to fila["rfc"]?.toString().orEmpty(),
                    "copia" to (fila["copia"]?.toString() == "true"),
                    "ok" to (fila["ok"]?.toString() == "true"),
                    "error" to fila["error"]?.toString().orEmpty()
                )
            }

        val errores = filas.count { it["ok"] != true }
        val cuerpo = buildString {
            append("""{"ok":true,"dias":$dias,"total":${filas.size},"errores":$errores,"items":[""")
            filas.forEachIndexed { i, f ->
                if (i > 0) append(",")
                append("{")
                append(""""fecha":"${escapar(f["fecha"].toString())}",""")
                append(""""tipo":"${escapar(f["tipo"].toString())}",""")
                append(""""para":"${escapar(f["para"].toString())}",""")
                append(""""asunto":"${escapar(f["asunto"].toString())}",""")
                append(""""rfc":"${escapar(f["rfc"].toString())}",""")
                append(""""copia":${f["copia"]},""")
                append(""""ok":${f["ok"]},""")
                append(""""error":"${escapar(f["error"].toString())}"""")
                append("}")
            }
            append("]}")
        }
        return ControllerResponse(200, cuerpo)
    }

    private fun escapar(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", " ")
        .replace("\r", " ")
}
