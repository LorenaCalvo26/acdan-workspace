package com.acdan.sat.scripts

import com.koupper.container.app
import com.koupper.os.env
import com.koupper.providers.aws.dynamo.DynamoClient
import java.time.Instant
import java.util.UUID

/**
 * Bitácora de correos enviados.
 *
 * Cada intento se guarda con su destinatario, el asunto, a qué cliente
 * corresponde y si salió o falló. Sirve para responder "¿le llegó?" sin
 * adivinar, y para ver de un vistazo lo que pasó un día concreto.
 *
 * No guarda el cuerpo del correo: solo el asunto y el resultado. El código de
 * acceso nunca se registra aquí.
 */
object EnvioLog {
    private fun db() = app.getInstance(DynamoClient::class)
    private fun tabla() = env("ACDAN_DOCS", required = false, default = "ACDAN_DOCS")

    fun registrar(
        tipo: String,
        para: String,
        asunto: String,
        rfc: String = "",
        copia: Boolean = false,
        ok: Boolean,
        error: String = ""
    ) {
        runCatching {
            val ahora = Instant.now()
            val item = mutableMapOf<String, String>(
                // Ordena por fecha al escanear y evita choques en el mismo segundo.
                "pk" to "envio#${ahora.toEpochMilli()}-${UUID.randomUUID().toString().take(8)}",
                "tipo" to "envio",
                "correo" to (tipo.ifBlank { "correo" }),
                "para" to para.trim(),
                "asunto" to asunto.trim(),
                "rfc" to rfc.trim().uppercase(),
                "copia" to copia.toString(),
                "ok" to ok.toString(),
                "error" to error.take(300),
                "createdAt" to ahora.toString()
            )
            if (item["para"].isNullOrBlank()) item["para"] = "(sin destinatario)"
            db().insertItem(tabla(), item)
        }.onFailure { println("[envio] no se pudo registrar: ${it.message}") }
    }
}
