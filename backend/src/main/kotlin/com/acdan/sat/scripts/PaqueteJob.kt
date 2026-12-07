package com.acdan.sat.scripts

import com.acdan.sat.controllers.ControllerResponse
import com.acdan.sat.controllers.Json
import com.koupper.container.app
import com.koupper.os.env
import com.koupper.providers.aws.dynamo.DynamoClient
import java.time.Instant
import java.time.YearMonth

/**
 * Paquete mensual, ejecutado en el worker.
 *
 * La Lambda de la API tiene 30 segundos y el paquete de una cartera grande
 * (miles de CFDI) no cabe ahí: la generación se cortaba y el despacho nunca
 * recibía su liga. Este trabajo corre en ECS, sin ese reloj, y hace lo mismo
 * que antes hacía la API: arma el ZIP, lo sube a S3 y avisa por correo.
 */
data class PaqueteJobRequest(
    val jobId: String = "",
    val despacho: String = "",
    val periodo: String = "",
    val enviar: Boolean = true
)

private fun dynamo() = app.getInstance(DynamoClient::class)
private fun jobsTable() = env("ACDAN_JOBS", required = false, default = "ACDAN_JOBS")
private fun clientesTable() = env("ACDAN_CLIENTES", required = false, default = "ACDAN_CLIENTES")

private fun estado(jobId: String, status: String, error: String = "") {
    if (jobId.isBlank()) return
    runCatching {
        val fila = mapOf(
            "pk" to jobId, "jobId" to jobId, "rfc" to "PAQUETE",
            "tipos" to "paquete", "status" to status, "periodo" to "",
            "error" to error.take(300), "updatedAt" to Instant.now().toString()
        )
        dynamo().insertItem(jobsTable(), fila)
    }
}

/** Clientes de la cartera con credencial rechazada: no bloquean el paquete. */
private fun pendientesPorCredencial(despacho: String): List<Pair<String, String>> =
    runCatching { dynamo().scanItems(clientesTable()) }.getOrDefault(emptyList())
        .filter { c ->
            val clave = c["despacho"]?.toString()?.uppercase().orEmpty().ifBlank { PaqueteDespacho.CLAVE_INDIVIDUALES }
            clave == despacho.uppercase() && c["requiereCredencial"]?.toString() == "true"
        }
        .map { c -> c["rfc"]?.toString().orEmpty() to c["nombre"]?.toString().orEmpty() }

private fun htmlPendientes(pendientes: List<Pair<String, String>>): String {
    if (pendientes.isEmpty()) return ""
    val detalle = pendientes.joinToString("<br/>") { (rfc, nombre) -> "· $rfc $nombre" }
    return "<div style=\"font-family:Helvetica,Arial,sans-serif;font-size:12px;color:#8B4A4A;background:#FBF3F3;" +
        "border:1px solid #EED9D9;border-radius:10px;padding:12px 14px;margin-top:14px;text-align:left;\">" +
        "<b>Pendiente(s) por credencial del SAT:</b><br/>$detalle<br/>" +
        "<span style=\"color:#9A7A7A;\">Corrige su contraseña y su paquete saldrá en la siguiente corrida.</span></div>"
}

/**
 * Arma el paquete del periodo y, si [PaqueteJobRequest.enviar], manda la liga
 * a quien corresponde: al despacho o, en la cartera individual, a los admins.
 */
val paqueteJob: (PaqueteJobRequest) -> ControllerResponse = job@{ req ->
    val despacho = req.despacho.trim().uppercase().ifBlank { PaqueteDespacho.CLAVE_INDIVIDUALES }
    val periodo = runCatching { YearMonth.parse(req.periodo) }.getOrNull()
        ?: CfdiStore.ultimoMesCerrado()

    estado(req.jobId, "armando_paquete")
    println("[paquete] ${if (req.jobId.isNotBlank()) req.jobId else "-"}: $despacho $periodo")

    val r = runCatching { PaqueteDespacho.generar(despacho, periodo) }.getOrElse { e ->
        val detalle = (e.message ?: e.javaClass.simpleName).take(300)
        println("[paquete] fallo al generar: $detalle")
        estado(req.jobId, "error", "No se pudo armar el paquete: $detalle")
        return@job ControllerResponse(500, """{"error":"PAQUETE_FALLIDO","detalle":"$detalle"}""")
    } ?: run {
        estado(req.jobId, "error", "La cartera no tiene CFDI de ese mes")
        return@job ControllerResponse(404, """{"error":"SIN_CFDI"}""")
    }

    val pendientes = pendientesPorCredencial(despacho)

    if (req.enviar) {
        val destinatarios = PaqueteDestinos.para(despacho)
        val (nombre, logo) = PaqueteDestinos.marca(despacho)
        val caduca = java.time.LocalDate.now().plusDays(30).toString()
        for (para in destinatarios.distinct()) {
            runCatching {
                EmailNotifier.notificarPaquete(
                    para = para,
                    nombreDespacho = nombre,
                    logoDespacho = logo,
                    periodo = periodo,
                    clientes = r.cliente,
                    archivos = r.archivos,
                    bytes = r.bytes,
                    liga = r.url,
                    caduca = caduca,
                    pendientes = htmlPendientes(pendientes)
                )
            }
        }
        PaqueteAutomatico.marcarEnviadoPublico(despacho, periodo.toString(), r)
    }

    estado(req.jobId, "listo")
    ControllerResponse(200, Json.obj(mapOf(
        "ok" to true,
        "despacho" to despacho,
        "periodo" to periodo.toString(),
        "clientes" to r.cliente,
        "archivos" to r.archivos,
        "bytes" to r.bytes,
        "liga" to r.url,
        "pendientes" to pendientes.size
    )))
}
