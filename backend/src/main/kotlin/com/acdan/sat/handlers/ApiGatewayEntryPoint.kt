package com.acdan.sat.handlers

import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.RequestHandler
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent
import com.acdan.sat.controllers.AuthController
import com.acdan.sat.controllers.ClienteController
import com.acdan.sat.controllers.ControllerResponse
import com.acdan.sat.controllers.DashboardController
import com.acdan.sat.controllers.PortalController
import com.acdan.sat.controllers.SatController
import com.acdan.sat.schemas.AuthCreateUserRequest
import com.acdan.sat.schemas.AuthChangePasswordRequest
import com.acdan.sat.schemas.AuthListUsersRequest
import com.acdan.sat.schemas.AuthLoginRequest
import com.acdan.sat.schemas.AuthMeRequest
import com.acdan.sat.schemas.BulkUploadRequest
import com.acdan.sat.schemas.ClienteForm
import com.acdan.sat.schemas.FrecuenciaForm
import com.acdan.sat.schemas.PortalEntrarRequest
import com.acdan.sat.schemas.PortalGenerarRequest
import com.acdan.sat.schemas.PortalPdfRequest
import com.acdan.sat.schemas.PortalTokenRequest
import com.acdan.sat.schemas.PrioridadCfdiRequest
import com.acdan.sat.schemas.SatSolicitarRequest
import com.acdan.sat.scripts.Auditoria
import com.acdan.sat.scripts.AuthStore
import com.koupper.container.app
import com.koupper.logging.LoggerFactory
import com.koupper.octopus.createDefaultConfiguration
import com.koupper.providers.files.fromJson
import com.koupper.providers.runtime.router.RuntimeRouterProvider
import http.routes.DocsRequest
import http.routes.JobStatusRequest
import server.setupApplication

class ApiGatewayEntryPoint : RequestHandler<APIGatewayProxyRequestEvent, APIGatewayProxyResponseEvent> {

    companion object {
        private val logger = LoggerFactory.get("ApiGatewayEntryPoint")
        @Volatile
        private var isInitialized = false

        init {
            ensureInitialized()
        }

        private fun ensureInitialized() {
            if (!isInitialized) {
                synchronized(this) {
                    if (!isInitialized) {
                        try {
                            val writableBase = java.io.File("/tmp/koupper-runtime")
                            writableBase.mkdirs()
                            java.io.File(writableBase, ".koupper").mkdirs()
                            System.setProperty("user.home", writableBase.absolutePath)
                            System.setProperty("user.dir", writableBase.absolutePath)

                            createDefaultConfiguration()
                            val router = app.getInstance(RuntimeRouterProvider::class)
                            setupApplication(router)
                            isInitialized = true
                            logger.info { "ACDAN SAT API Gateway Entry Point initialized successfully." }
                        } catch (e: Exception) {
                            logger.error(e) { "Could not initialize API Gateway Entry Point: ${e.message}" }
                        }
                    }
                }
            }
        }
    }

    override fun handleRequest(
        request: APIGatewayProxyRequestEvent,
        context: Context?
    ): APIGatewayProxyResponseEvent {
        ensureInitialized()

        val path = request.path ?: "/"
        val method = request.httpMethod ?: "GET"
        val origin = corsOrigin(request)

        // Invocación directa de EventBridge Scheduler (no trae path/method de API Gateway):
        // corre el tick del programador en vez de ruteo HTTP.
        if (request.path.isNullOrBlank() && request.httpMethod.isNullOrBlank()) {
            logger.info { "Handling Scheduler tick invocation" }
            val tick = com.acdan.sat.scripts.schedulerTick(emptyMap())
            return buildResponse(tick.statusCode, tick.body)
        }

        val bodyJson = request.body ?: "{}"

        logger.info { "Handling HTTP Request: $method $path" }

        if (method.equals("OPTIONS", ignoreCase = true)) {
            return buildResponse(200, "", origin)
        }

        // Toda ruta de staff exige un JWT válido. El portal del cliente y el
        // login/contacto quedan fuera porque tienen su propia validación o son
        // puntos de entrada públicos.
        if (!esRutaPublica(path, method)) {
            val token = tokenBearer(request)
                ?: return buildResponse(401, """{"error":"TOKEN_REQUERIDO"}""", origin)

            val sesion = runCatching { AuthStore.verificarJwt(token) }.getOrNull()
                ?: return buildResponse(401, """{"error":"TOKEN_INVALIDO"}""", origin)

            val rol = sesion["rol"]
            if (rol != "ADMIN" && rol != "OPERADOR") {
                return buildResponse(403, """{"error":"SOLO_STAFF"}""", origin)
            }

            // Bitácora: quién hizo qué. Solo acciones que cambian algo; nunca se
            // guardan contraseñas, únicamente el RFC o el correo involucrado.
            registrarAuditoria(path, method, sesion["email"]?.toString().orEmpty(), bodyJson)
        }

        return try {
            val res: ControllerResponse = when {
                path == "/health" -> ControllerResponse(200, """{"status":"ok"}""")
                path == "/api/v1/contact" && method == "POST" -> com.acdan.sat.controllers.ContactController.procesarContacto(bodyJson.fromJson<com.acdan.sat.schemas.ContactFormRequest>())
                path == "/api/v1/prospectos/listar" && method == "POST" -> com.acdan.sat.controllers.ProspectoController.listar(bodyJson.fromJson<com.acdan.sat.controllers.ProspectoRequest>())
                path == "/api/v1/prospectos/guardar" && method == "POST" -> com.acdan.sat.controllers.ProspectoController.guardar(bodyJson.fromJson<com.acdan.sat.controllers.ProspectoRequest>())
                path == "/api/v1/prospectos/bulk" && method == "POST" -> com.acdan.sat.controllers.ProspectoController.bulk(bodyJson.fromJson<com.acdan.sat.controllers.ProspectosBulkRequest>())
                path == "/api/v1/prospectos/reenviar" && method == "POST" -> com.acdan.sat.controllers.ProspectoController.reenviar(bodyJson.fromJson<com.acdan.sat.controllers.ProspectoRequest>())
                path == "/api/v1/prospectos/baja" && method == "POST" -> com.acdan.sat.controllers.ProspectoController.baja(bodyJson.fromJson<com.acdan.sat.controllers.ProspectoBajaRequest>())
                path == "/api/v1/envios" && method == "POST" -> com.acdan.sat.controllers.EnvioController.listar(bodyJson.fromJson<com.acdan.sat.controllers.EnviosRequest>())
                path == "/api/v1/auditoria" && method == "GET" -> com.acdan.sat.controllers.AuditoriaController.listar(tokenBearer(request).orEmpty())
                path == "/api/v1/stats" && method == "GET" -> DashboardController.stats()
                path == "/api/v1/clientes/fallos" && method == "GET" -> ClienteController.fallosCredencial()
                path == "/api/v1/clientes/credencial" && method == "POST" -> ClienteController.actualizarCredencial(bodyJson.fromJson<com.acdan.sat.schemas.CredencialForm>())
                path == "/api/v1/clientes/resumen" && method == "GET" -> DashboardController.resumen()
                path == "/api/v1/clientes" && method == "GET" -> ClienteController.listPaginated(20, null)
                path == "/api/v1/clientes/todos" && method == "GET" -> ClienteController.list()
                path == "/api/v1/clientes" && method == "POST" -> ClienteController.upsert(bodyJson.fromJson<ClienteForm>())
                path == "/api/v1/clientes/bulk" && method == "POST" -> ClienteController.bulk(bodyJson.fromJson<BulkUploadRequest>())
                path == "/api/v1/clientes/frecuencia" && method == "POST" -> {
                    val dto = bodyJson.fromJson<FrecuenciaForm>()
                    if (dto.rfc.isBlank()) ControllerResponse(400, """{"error":"RFC_REQUIRED"}""")
                    else ClienteController.frecuencia(dto.rfc, dto)
                }
                path == "/api/v1/clientes/orden-cfdi" && method == "POST" ->
                    ClienteController.ordenCfdi(bodyJson.fromJson<PrioridadCfdiRequest>())
                path == "/api/v1/clientes/eliminar" && method == "POST" -> {
                    val dto = bodyJson.fromJson<DocsRequest>()
                    ClienteController.eliminar(dto.rfc)
                }
                path == "/api/v1/clientes/adelantar" && method == "POST" -> {
                    val dto = bodyJson.fromJson<DocsRequest>()
                    ClienteController.adelantar(dto.rfc)
                }
                path == "/api/v1/despachos/logo-url" && method == "POST" -> com.acdan.sat.controllers.DespachoController.logoUrl(bodyJson.fromJson<com.acdan.sat.controllers.LogoRequest>())
                path == "/api/v1/despachos/logo" && method == "POST" -> com.acdan.sat.controllers.DespachoController.logoGuardar(bodyJson.fromJson<com.acdan.sat.controllers.LogoGuardarRequest>())
                path == "/api/v1/config/logo-url" && method == "POST" -> com.acdan.sat.controllers.ConfigController.logoUrlPilli(bodyJson.fromJson<com.acdan.sat.controllers.LogoPilliRequest>())
                path == "/api/v1/auth/avatar-url" && method == "POST" -> com.acdan.sat.controllers.AvatarController.firmar(bodyJson.fromJson<com.acdan.sat.controllers.AvatarFirmaRequest>())
                path == "/api/v1/auth/avatar" && method == "POST" -> com.acdan.sat.controllers.AvatarController.guardar(bodyJson.fromJson<com.acdan.sat.controllers.AvatarGuardarRequest>())
                path == "/api/v1/config/logo" && method == "POST" -> com.acdan.sat.controllers.ConfigController.logoGuardarPilli(bodyJson.fromJson<com.acdan.sat.controllers.LogoPilliRequest>())
                path == "/api/v1/despachos/bienvenida" && method == "POST" -> com.acdan.sat.controllers.DespachoController.bienvenida(bodyJson.fromJson<com.acdan.sat.controllers.LogoRequest>())
                path == "/api/v1/despachos/paquete" && method == "POST" -> com.acdan.sat.controllers.DespachoController.paquete(bodyJson.fromJson<com.acdan.sat.controllers.PaqueteDespachoRequest>())
                path == "/api/v1/despachos/list" && method == "POST" -> com.acdan.sat.controllers.DespachoController.listar()
                path == "/api/v1/despachos/guardar" && method == "POST" -> com.acdan.sat.controllers.DespachoController.guardar(bodyJson.fromJson<com.acdan.sat.controllers.DespachoForm>())
                path == "/api/v1/despachos/eliminar" && method == "POST" -> com.acdan.sat.controllers.DespachoController.eliminar(bodyJson.fromJson<DocsRequest>().rfc)
                path == "/api/v1/clientes/corridas" && method == "POST" -> ClienteController.corridas()
                path == "/api/v1/clientes/reintentar" && method == "POST" -> ClienteController.reintentarCorrida(bodyJson.fromJson<com.acdan.sat.controllers.ReintentarRequest>())
                path == "/api/v1/clientes/correr-cfdi" && method == "POST" -> ClienteController.correrCfdi(bodyJson.fromJson<com.acdan.sat.controllers.CorrerCfdiRequest>())
                path == "/api/v1/config/cfdi/leer" && method == "POST" -> com.acdan.sat.controllers.ConfigController.leer(bodyJson.fromJson<com.acdan.sat.controllers.ConfigRequest>())
                path == "/api/v1/config/cfdi/guardar" && method == "POST" -> com.acdan.sat.controllers.ConfigController.guardar(bodyJson.fromJson<com.acdan.sat.controllers.ConfigRequest>())
                path == "/api/v1/sat/solicitar" && method == "POST" -> SatController.solicitar(bodyJson.fromJson<SatSolicitarRequest>())
                // El portal del contribuyente usa sus propias rutas: el controlador
                // autoriza con el token CLIENTE del cuerpo y solo devuelve lo suyo.
                path == "/api/v1/portal/cfdi/listar" && method == "POST" -> com.acdan.sat.controllers.CfdiController.listar(bodyJson.fromJson<com.acdan.sat.controllers.CfdiConsulta>())
                path == "/api/v1/portal/cfdi/archivo" && method == "POST" -> com.acdan.sat.controllers.CfdiController.archivo(bodyJson.fromJson<com.acdan.sat.controllers.CfdiArchivo>())
                path == "/api/v1/portal/cfdi/paquete" && method == "POST" -> com.acdan.sat.controllers.CfdiController.paquete(bodyJson.fromJson<com.acdan.sat.controllers.CfdiPaquete>())
                path == "/api/v1/cfdi/listar" && method == "POST" -> com.acdan.sat.controllers.CfdiController.listar(bodyJson.fromJson<com.acdan.sat.controllers.CfdiConsulta>())
                path == "/api/v1/cfdi/sincronizar" && method == "POST" -> com.acdan.sat.controllers.CfdiController.sincronizar(bodyJson.fromJson<com.acdan.sat.controllers.CfdiConsulta>())
                path == "/api/v1/cfdi/archivo" && method == "POST" -> com.acdan.sat.controllers.CfdiController.archivo(bodyJson.fromJson<com.acdan.sat.controllers.CfdiArchivo>())
                path == "/api/v1/cfdi/paquete" && method == "POST" -> com.acdan.sat.controllers.CfdiController.paquete(bodyJson.fromJson<com.acdan.sat.controllers.CfdiPaquete>())
                path == "/api/v1/cfdi/evidencia" && method == "POST" -> com.acdan.sat.controllers.CfdiController.evidencia(bodyJson.fromJson<com.acdan.sat.controllers.CfdiConsulta>())
                path == "/api/v1/cfdi/reprocesar" && method == "POST" -> com.acdan.sat.controllers.CfdiController.reprocesar(bodyJson.fromJson<com.acdan.sat.controllers.CfdiConsulta>())
                path == "/api/v1/cfdi/totales" && method == "POST" -> com.acdan.sat.controllers.CfdiController.guardarTotales(bodyJson.fromJson<com.acdan.sat.controllers.CfdiTotales>())
                path == "/api/v1/sat/status" && method == "POST" -> {
                    val dto = bodyJson.fromJson<JobStatusRequest>()
                    SatController.status(dto.jobId)
                }
                path == "/api/v1/sat/historial" && method == "POST" -> {
                    val dto = bodyJson.fromJson<DocsRequest>()
                    SatController.historial(dto.rfc)
                }
                path == "/api/v1/sat/salud" && method == "GET" -> SatController.salud()
                path == "/api/v1/docs/por-rfc" && method == "POST" -> {
                    val dto = bodyJson.fromJson<DocsRequest>()
                    SatController.docsPorRfc(dto.rfc)
                }
                path == "/api/v1/scheduler/tick" || path == "/scheduler/tick" ->
                    com.acdan.sat.scripts.schedulerTick(emptyMap())
                path == "/api/v1/auth/login" && method == "POST" -> AuthController.login(bodyJson.fromJson<AuthLoginRequest>())
                path == "/api/v1/auth/me" && method == "POST" -> AuthController.me(bodyJson.fromJson<AuthMeRequest>())
                path == "/api/v1/auth/usuarios" && method == "POST" -> AuthController.crearUsuario(bodyJson.fromJson<AuthCreateUserRequest>())
                path == "/api/v1/auth/usuarios/eliminar" && method == "POST" -> AuthController.eliminarUsuario(bodyJson.fromJson<com.acdan.sat.schemas.AuthBorrarRequest>())
                path == "/api/v1/auth/usuarios/list" && method == "POST" -> AuthController.listarUsuarios(bodyJson.fromJson<AuthListUsersRequest>())
                path == "/api/v1/auth/password" && method == "POST" -> AuthController.cambiarPassword(bodyJson.fromJson<AuthChangePasswordRequest>())
                path == "/api/v1/portal/codigo/generar" && method == "POST" -> PortalController.generar(bodyJson.fromJson<PortalGenerarRequest>())
                path == "/api/v1/portal/codigo/revocar" && method == "POST" -> PortalController.revocar(bodyJson.fromJson<PortalGenerarRequest>())
                path == "/api/v1/portal/password/definir" && method == "POST" -> PortalController.definirPassword(bodyJson.fromJson<com.acdan.sat.schemas.PortalDefinirPasswordRequest>())
                path == "/api/v1/portal/password/crear" && method == "POST" -> PortalController.crearPassword(bodyJson.fromJson<com.acdan.sat.schemas.PortalPasswordRequest>())
                path == "/api/v1/portal/entrar" && method == "POST" -> PortalController.entrar(bodyJson.fromJson<PortalEntrarRequest>())
                path == "/api/v1/portal/sesion" && method == "POST" -> PortalController.sesion(bodyJson.fromJson<PortalTokenRequest>())
                path == "/api/v1/portal/resumen" && method == "POST" -> PortalController.resumen(bodyJson.fromJson<PortalTokenRequest>())
                path == "/api/v1/portal/docs" && method == "POST" -> PortalController.docs(bodyJson.fromJson<PortalTokenRequest>())
                path == "/api/v1/portal/marca" && method == "POST" -> com.acdan.sat.controllers.PortalController.marca(bodyJson.fromJson<com.acdan.sat.schemas.PortalMarcaRequest>())
                path == "/api/v1/portal/pdf" && method == "POST" -> PortalController.pdf(bodyJson.fromJson<PortalPdfRequest>())
                else -> ControllerResponse(404, """{"error":"ROUTE_NOT_FOUND","path":"$path"}""")
            }

            // Si la petición encoló trabajo, encender el worker on-demand.
            if (res.statusCode == 200 && path in setOf(
                    "/api/v1/sat/solicitar",
                    "/api/v1/clientes/adelantar",
                    "/api/v1/cfdi/sincronizar",
                    "/api/v1/cfdi/reprocesar"
                )
            ) {
                com.acdan.sat.scripts.EcsScaler.ensureWorker()
            }

            buildResponse(res.statusCode, res.body, origin)
        } catch (e: Exception) {
            logger.error(e) { "Error processing request $method $path: ${e.message}" }
            buildResponse(500, """{"error":"INTERNAL_SERVER_ERROR","message":"${e.message}"}""", origin)
        }
    }

    private fun esRutaPublica(path: String, method: String): Boolean {
        if (path == "/health") return true
        if (path == "/api/v1/contact" && method.equals("POST", ignoreCase = true)) return true
        if (path == "/api/v1/auth/login" && method.equals("POST", ignoreCase = true)) return true
        // El portal valida su propio JWT CLIENTE desde el cuerpo de la petición.
        if (path.startsWith("/api/v1/portal/")) return true

        // La baja de un prospecto llega desde la liga del correo: el token es el secreto.
        if (path == "/api/v1/prospectos/baja" && method.equals("POST", ignoreCase = true)) return true

        return false
    }

    /**
     * Registra en la bitácora las acciones que cambian algo. La etiqueta es fija
     * por ruta y el detalle sale del cuerpo, solo con RFC o correo: nunca se
     * guardan contraseñas ni tokens.
     */
    private fun registrarAuditoria(path: String, method: String, quien: String, cuerpo: String) {
        if (quien.isBlank()) return
        val etiquetas = mapOf(
            "/api/v1/clientes" to "Contribuyente guardado",
            "/api/v1/clientes/bulk" to "Carga masiva de contribuyentes",
            "/api/v1/clientes/eliminar" to "Contribuyente borrado",
            "/api/v1/clientes/adelantar" to "Corrida adelantada",
            "/api/v1/despachos" to "Despacho guardado",
            "/api/v1/despachos/eliminar" to "Despacho borrado",
            "/api/v1/despachos/logo" to "Logo de despacho actualizado",
            "/api/v1/despachos/paquete" to "Paquete del mes generado",
            "/api/v1/despachos/bienvenida" to "Bienvenida de despacho enviada",
            "/api/v1/auth/usuarios" to "Usuario dado de alta",
            "/api/v1/auth/usuarios/eliminar" to "Usuario borrado",
            "/api/v1/portal/codigo/generar" to "Acceso al portal generado",
            "/api/v1/portal/codigo/revocar" to "Acceso al portal revocado",
            "/api/v1/cfdi/sincronizar" to "Sincronización de CFDI",
            "/api/v1/sat/solicitar" to "Corrida solicitada"
        )
        val accion = etiquetas[path] ?: return
        if (method.equals("GET", ignoreCase = true)) return

        val detalle = listOf("rfc", "email", "nombre")
            .mapNotNull { campo ->
                Regex("\"$campo\"\\s*:\\s*\"([^\"]{1,80})\"").find(cuerpo)?.groupValues?.get(1)
            }
            .joinToString(" · ")
        Auditoria.registrar(quien, accion, detalle)
    }

    private fun tokenBearer(request: APIGatewayProxyRequestEvent): String? {
        val authorization = header(request, "Authorization") ?: return null

        return Regex("^Bearer\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(authorization.trim())
            ?.groupValues
            ?.get(1)
            ?.trim()
            ?.ifBlank { null }
    }

    private fun header(request: APIGatewayProxyRequestEvent, name: String): String? =
        request.headers
            ?.entries
            ?.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value

    /**
     * Devuelve el origen del navegador si está en CORS_ORIGINS. No se usa "*"
     * en producción: la lista la inyecta Terraform y solo incluye portal/web.
     */
    private fun corsOrigin(request: APIGatewayProxyRequestEvent): String? {
        val origin = header(request, "Origin")?.trim()?.trimEnd('/') ?: return null
        val permitidos = (System.getenv("CORS_ORIGINS") ?: "")
            .split(",")
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
            .toSet()

        if (permitidos.isEmpty()) return null
        if ("*" in permitidos) return "*"
        return origin.takeIf { it in permitidos }
    }

    private fun buildResponse(
        statusCode: Int,
        body: String,
        origin: String? = null
    ): APIGatewayProxyResponseEvent {
        val headers = mutableMapOf(
            "Content-Type" to "application/json",
            "Access-Control-Allow-Headers" to "Content-Type,Authorization,X-Amz-Date,X-Api-Key,X-Amz-Security-Token",
            "Access-Control-Allow-Methods" to "GET,POST,PUT,PATCH,DELETE,OPTIONS",
            "Vary" to "Origin"
        )
        if (!origin.isNullOrBlank()) {
            headers["Access-Control-Allow-Origin"] = origin
        }

        return APIGatewayProxyResponseEvent()
            .withStatusCode(statusCode)
            .withBody(body)
            .withHeaders(headers)
    }
}
