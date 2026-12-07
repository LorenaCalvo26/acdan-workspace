package com.acdan.sat.controllers

import com.acdan.sat.schemas.*
import com.acdan.sat.scripts.Auditoria
import com.acdan.sat.scripts.CfdiStore
import com.acdan.sat.scripts.EmailNotifier
import com.acdan.sat.scripts.CredentialStore
import com.acdan.sat.scripts.EcsScaler
import com.acdan.sat.scripts.Programacion
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.koupper.container.app
import com.koupper.os.env
import com.koupper.providers.aws.dynamo.DynamoClient
import com.koupper.shared.validators.core.validate
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Controlador de gestión de clientes.
 * Encargado del alta, edición de frecuencias, eliminación y listados paginados de clientes.
 *
 * Utiliza Koupper [DynamoClient] para la persistencia no relacional y
 * [CredentialStore] (SSM SecureString) para las credenciales CIEC.
 */
object ClienteController {

    private fun dynamo() = app.getInstance(DynamoClient::class)
    private fun docsTable() = env("ACDAN_DOCS", required = false, default = "ACDAN_DOCS")
    private fun clientesTable() = env("ACDAN_CLIENTES", required = false, default = "ACDAN_CLIENTES")

    /**
     * Inserta o actualiza un cliente individual.
     * La contraseña/CIEC se cifra y almacena en SSM Parameter Store bajo `/pilli/sat/{RFC}`.
     *
     * @param payload Formulario con la información del cliente.
     * @return [ControllerResponse] indicando resultado HTTP 200 o 400.
     */
    fun upsert(payload: ClienteForm): ControllerResponse {
        val norm = payload.normalizado()
        // Nombre/email opcionales: si no se proporcionan, se asigna el RFC como nombre predeterminado.
        val form = if (norm.nombre.isBlank()) norm.copy(nombre = norm.rfc.trim().uppercase()) else norm
        val rfc = form.rfc.trim().uppercase()
        val previos = runCatching { dynamo().getItem(clientesTable(), "pk", rfc) }.getOrNull()
        // Rotar Contraseña solo si viene con valor: en edición el campo vacío
        // conserva el secreto (las CIEC se rotan en el SAT cada cierto tiempo).
        val rotar = form.ciec.isNotBlank()
        if (previos == null && !rotar) return ControllerResponse(400, """{"error":"VALIDATION","details":[{"field":"ciec","messages":["must_not_be_blank"]}]}""")
        val v = validate(if (!rotar) form.copy(ciec = "________________") else form, clienteSchema())
        if (!v.ok) return ControllerResponse(400, """{"error":"VALIDATION","details":${v.errors}}""")

        // 1. Contraseña/CIEC -> SSM SecureString, jamás a Dynamo (solo al rotar o en alta)
        if (rotar) CredentialStore.put(rfc, form.ciec)

        // 2. Cliente -> Dynamo sin password
        val ahora = Instant.now()
        val now = ahora.toString()
        // Los campos del portal del cliente sobreviven a re-guardados del formulario.
        // (previos ya se leyó arriba para validar/rotar la Contraseña.)
        //
        // Programación:
        //   - Si viene fecha, es la próxima corrida y a partir de ahí se repite
        //     el mismo día de cada mes (hora local de México).
        //   - Si no viene fecha y el cliente ya era mensual, se conserva tal cual.
        //   - Si es un alta sin fecha (compatibilidad con Excel viejo), se queda
        //     el comportamiento anterior: primera corrida con jitter y luego
        //     cada `frecuenciaDias`.
        val fecha = form.fechaProgramada.trim()
        val hora = form.horaProgramada.trim()
        var programacion = previos?.get("programacion")?.toString().orEmpty().ifBlank { "intervalo" }
        var diaProgramacion = previos?.get("diaProgramacion")?.toString().orEmpty()
        var horaProgramacion = previos?.get("horaProgramacion")?.toString().orEmpty()
        val next: String

        if (fecha.isNotBlank()) {
            val instante = try {
                Programacion.parseFechaHora(fecha, hora)
            } catch (e: IllegalArgumentException) {
                return ControllerResponse(400, """{"error":"${e.message}"}""")
            }
            if (!instante.isAfter(ahora)) return ControllerResponse(400, """{"error":"FECHA_PASADA"}""")
            programacion = "mensual"
            diaProgramacion = Programacion.diaDe(fecha).toString()
            horaProgramacion = Programacion.normalizarHora(hora)
            next = instante.toString()
        } else if (programacion == "mensual" && previos != null) {
            val horaPrevia = horaProgramacion.ifBlank { Programacion.HORA_DEFAULT }
            val diaPrevio = diaProgramacion.toIntOrNull()
                ?: runCatching { Instant.parse(previos["proximoRun"].toString()).atZone(Programacion.zona).dayOfMonth }.getOrNull()
                ?: ahora.atZone(Programacion.zona).dayOfMonth
            horaProgramacion = horaPrevia
            diaProgramacion = diaPrevio.toString()
            val proximoPrevio = previos["proximoRun"]?.toString()
                ?.let { runCatching { Instant.parse(it) }.getOrNull() }
            // Se conserva aunque ya haya vencido: el scheduler la tomará en el
            // siguiente tick. Recalcular aquí retrasaría un mes una corrida debida.
            next = proximoPrevio?.toString()
                ?: Programacion.siguienteMensual(ahora, diaPrevio, horaPrevia).toString()
        } else if (previos == null) {
            val jitterMin = (0..120).random()
            next = ahora.plus(jitterMin.toLong(), ChronoUnit.MINUTES).toString()
            programacion = "intervalo"
        } else {
            next = previos["proximoRun"]?.toString()
                ?: ahora.plus(form.frecuenciaDias.toLong(), ChronoUnit.DAYS).toString()
            programacion = "intervalo"
        }

        val item = mutableMapOf(
            "pk" to rfc,
            "rfc" to rfc,
            "nombre" to form.nombre,
            "email" to form.email,
            "tipos" to form.tipos.joinToString(","),
            "frecuenciaDias" to form.frecuenciaDias.toString(),
            "programacion" to programacion,
            "diaProgramacion" to diaProgramacion,
            "horaProgramacion" to horaProgramacion,
            "ordenCfdi" to (
                previos?.get("ordenCfdi")?.toString()?.takeIf { it.isNotBlank() }
                    ?: ahora.toEpochMilli().toString()
                ),
            "activo" to "true",
            "tieneCiec" to "true",
            "proximoRun" to next,
            "cfdiMensual" to form.cfdiMensual.toString(),
            "despacho" to form.despacho.trim().uppercase(),
            "cfdiDesde" to (previos?.get("cfdiDesde")?.toString() ?: com.acdan.sat.scripts.CfdiStore.ultimoMesCerrado().toString()),
            "updatedAt" to now
        )
        // Se conserva tal cual el acceso que ya tenía el cliente. Antes se
        // copiaban solo el código y el salt, y la CONTRASEÑA se perdía en cada
        // guardado: el cliente quedaba sin contraseña y sin código, sin forma
        // de entrar y sin que nadie lo notara.
        listOf(
            "portalCodigoHash", "portalSalt", "portalActivo", "portalUltimoAcceso",
            "portalPasswordHash", "portalPasswordSalt", "portalPasswordDesde"
        ).forEach { campo ->
            previos?.get(campo)?.toString()?.takeIf { it.isNotBlank() }?.let { item[campo] = it }
        }
        dynamo().insertItem(clientesTable(), item)
        // Acceso automático: alta con correo, o correo agregado después sin
        // acceso previo. Re-guardados normales no regeneran nada.
        if (form.email.isNotBlank()) {
            val emailPrevio = previos?.get("email")?.toString().orEmpty().trim()
            val teniaEmail = emailPrevio.isNotBlank()
            val teniaAcceso = previos?.get("portalActivo")?.toString() == "true"
            // Si el correo cambió, el aviso anterior se fue a una dirección que
            // no era: se reenvía con un código nuevo (y el viejo deja de servir).
            val emailCambio = teniaEmail && !emailPrevio.equals(form.email.trim(), ignoreCase = true)
            val tienePassword = !previos?.get("portalPasswordHash")?.toString().isNullOrBlank()
            // Con contraseña propia no se toca su llave: solo se reenvía acceso
            // cuando de verdad le falta.
            if (!tienePassword && (!teniaEmail || !teniaAcceso || emailCambio)) {
                runCatching { PortalController.generarPara(rfc) }
            }
        }
        return ControllerResponse(200, """{"ok":true,"rfc":"$rfc"}""")
    }

    /**
     * Procesa una carga masiva de clientes de forma eficiente.
     * Guarda credenciales en SSM SecureString y persiste registros de clientes en DynamoDB.
     *
     * @param payload Objeto con la lista de filas a importar.
     * @return [ControllerResponse] con conteo de insertados y errores.
     */
    /** Convierte los errores del validador en algo que se entienda en el reporte. */
    private fun traducirErrores(bruto: String): String {
        val partes = mutableListOf<String>()
        for (m in Regex("field=(\\w+), messages=\\[([^\\]]*)\\]").findAll(bruto)) {
            val campo = m.groupValues[1]
            val msgs = m.groupValues[2]
            partes += when (campo) {
                "rfc" -> if (msgs.contains("must_not_be_blank")) "el RFC es obligatorio" else "el RFC no tiene formato válido"
                "ciec" -> if (msgs.contains("must_not_be_blank")) "falta la contraseña del SAT"
                          else "la contraseña del SAT debe tener al menos 8 caracteres"
                "nombre" -> "el nombre es demasiado largo"
                "email" -> "el correo no es válido"
                else -> "$campo: $msgs"
            }
        }
        if (partes.isEmpty()) {
            partes += when {
                bruto.contains("invalid_rfc") || bruto.contains("RFC_INVALIDO") ->
                    "el RFC no tiene formato válido"
                bruto.contains("FECHA_INVALIDA:") -> ("la fecha no se entiende: llegó «" + bruto.substringAfter("FECHA_INVALIDA:").take(30) + "»")
                bruto.contains("FECHA_PASADA") ->
                    "la fecha de la próxima corrida ya pasó; pon una fecha futura"
                bruto.contains("FECHA_INVALIDA") ->
                    "la fecha no se entiende; usa AAAA-MM-DD o DD/MM/AAAA"
                bruto.contains("HORA_INVALIDA") ->
                    "la hora no se entiende; usa HH:MM"
                bruto.contains("EMAIL_YA_REGISTRADO") ->
                    "esa cuenta ya existe"
                else -> bruto.trim()
            }
        }
        return partes.joinToString("; ")
    }
    fun bulk(payload: BulkUploadRequest): ControllerResponse {
        val schema = bulkRowSchema()
        val ok = mutableListOf<String>()
        val errors = mutableListOf<String>()
        
        payload.rows.forEachIndexed { i, row ->
            val norm = row.normalizado()
            val v = validate(norm, schema)
            if (!v.ok) {
                errors.add("Fila ${i + 2} · ${norm.rfc.trim().uppercase().ifBlank { "sin RFC" }}: ${traducirErrores(v.errors.toString())}")
                return@forEachIndexed
            }
            val res = upsert(
                ClienteForm(
                    rfc = norm.rfc,
                    nombre = norm.nombre,
                    email = norm.email,
                    ciec = norm.ciec,
                    tipos = norm.tipos,
                    frecuenciaDias = norm.frecuenciaDias,
                    fechaProgramada = norm.fechaProgramada,
                    horaProgramada = norm.horaProgramada,
                    despacho = norm.despacho
                )
            )
            if (res.statusCode == 200) ok.add(row.rfc.uppercase())
            else errors.add("Fila ${i + 2} · ${norm.rfc.trim().uppercase()}: ${traducirErrores(res.body)}")
        }

        return ControllerResponse(200, """{"ok":true,"insertados":${ok.size},"errores":${errors.size},"detalle":${toJsonArray(errors)}}""")
    }

    /**
     * Consulta paginada de clientes utilizando fragmentos indexados de DynamoDB ([DynamoClient.scanItemsPaginatedChunk]).
     * Evita problemas de rendimiento por escaneo total de tabla en memoria.
     *
     * @param limit Límite máximo de elementos a recuperar.
     * @param cursorToken Token opcional de paginación previa.
     * @return [ControllerResponse] con la lista de elementos y el siguiente token de cursor.
     */
    fun listPaginated(limit: Int = 20, cursorToken: String? = null): ControllerResponse {
        val (items, nextToken) = dynamo().scanItemsPaginatedChunk(
            tableName = clientesTable(),
            limit = limit,
            cursorToken = cursorToken
        )
        val jsonItems = items.joinToString(",", "[", "]") { Json.obj(it, max = 300) }
        val nextTokenEscaped = nextToken?.let { "\"$it\"" } ?: "null"
        val responseJson = """{"items":$jsonItems,"cursorToken":$nextTokenEscaped,"hasMore":${nextToken != null}}"""
        return ControllerResponse(200, responseJson)
    }

    /**
     * Consulta general de clientes (versión legacy / fallback sin paginación).
     */
    fun list(): ControllerResponse {
        val items = dynamo().scanItems(clientesTable())
        val json = items.joinToString(",", "[", "]") { Json.obj(it, max = 300) }
        return ControllerResponse(200, json)
    }

    /**
     * Elimina un cliente por su RFC y remueve su credencial de SSM Parameter Store.
     *
     * @param rfc Registro Federal de Contribuyentes.
     * @return [ControllerResponse] con el resultado del borrado.
     */
    /**
     * Contribuyentes a los que el SAT les rechazó el acceso en su última
     * corrida. La admin los ve en una lista y puede corregir la contraseña,
     * reintentar o borrarlos.
     */
    fun fallosCredencial(): ControllerResponse {
        val jobsTable = env("ACDAN_JOBS", required = false, default = "ACDAN_JOBS")
        // Último trabajo por RFC
        val ultimo = runCatching { dynamo().scanItems(jobsTable) }
            .getOrDefault(emptyList())
            .groupBy { it["rfc"]?.toString()?.uppercase().orEmpty() }
            .mapNotNull { (_, lista) -> lista.maxByOrNull { it["updatedAt"]?.toString().orEmpty() } }

        val rechazados = ultimo.filter {
            it["failureTipo"]?.toString() == "CREDENCIAL" || it["status"]?.toString() == "error" &&
                it["error"]?.toString()?.lowercase()?.contains("contrase") == true
        }.associateBy { it["rfc"]?.toString()?.uppercase().orEmpty() }

        val clientes = runCatching { dynamo().scanItems(clientesTable()) }.getOrDefault(emptyList())
        val items = clientes.mapNotNull { c ->
            val rfc = c["rfc"]?.toString()?.uppercase().orEmpty()
            val job = rechazados[rfc] ?: return@mapNotNull null
            mapOf(
                "rfc" to rfc,
                "nombre" to c["nombre"]?.toString().orEmpty(),
                "email" to c["email"]?.toString().orEmpty(),
                "motivo" to (job["error"]?.toString().orEmpty()),
                "cuando" to job["updatedAt"]?.toString().orEmpty(),
                "despacho" to c["despacho"]?.toString().orEmpty()
            )
        }.sortedBy { it["nombre"]?.toString().orEmpty() }

        val json = jacksonObjectMapper().writeValueAsString(mapOf("items" to items))
        return ControllerResponse(200, json)
    }

    /** Cambia solo la contraseña del SAT, conservando el resto del cliente. */
    fun actualizarCredencial(payload: CredencialForm): ControllerResponse {
        val key = payload.rfc.trim().uppercase()
        if (!RFC_REGEX.matches(key)) return ControllerResponse(400, """{"error":"RFC_INVALIDO"}""")
        val clave = payload.ciec.trim()
        if (clave.length < 8) return ControllerResponse(400, """{"error":"PASSWORD_MIN_8"}""")

        val item = runCatching { dynamo().getItem(clientesTable(), "pk", key) }.getOrNull()
            ?: return ControllerResponse(404, """{"error":"CLIENTE_NO_ENCONTRADO"}""")

        runCatching { CredentialStore.put(key, clave) }
            .getOrElse { return ControllerResponse(500, """{"error":"ERROR_CREDENCIAL"}""") }

        val merged = item.toMutableMap()
        merged["tieneCiec"] = "true"
        // Con la contraseña nueva se reanuda el reintento automático.
        merged["requiereCredencial"] = "false"
        merged["updatedAt"] = java.time.Instant.now().toString()
        runCatching { dynamo().insertItem(clientesTable(), merged.mapValues { it.value.toString() }) }

        Auditoria.registrar(
            Auditoria.quien(payload.token),
            "Credencial del SAT actualizada",
            key
        )
        return ControllerResponse(200, """{"ok":true,"rfc":"$key"}""")
    }

    fun eliminar(rfc: String): ControllerResponse {
        val key = rfc.trim().uppercase()
        if (key.isBlank()) return ControllerResponse(400, """{"error":"RFC_REQUIRED"}""")
        if (!RFC_REGEX.matches(key)) return ControllerResponse(400, """{"error":"RFC_INVALIDO"}""")
        
        // 1. Borrar cliente en ACDAN_CLIENTES
        runCatching { dynamo().deleteItem(clientesTable(), mapOf("pk" to key)) }
        
        // 2. Borrar credencial cifrada en SSM Parameter Store
        val secretBorrado = runCatching { CredentialStore.delete(key) }.getOrDefault(false)

        // 3. Borrar dictámenes y documentos en ACDAN_DOCS
        val docsTable = env("ACDAN_DOCS", required = false, default = "ACDAN_DOCS")
        val docsDelRfc = runCatching { dynamo().scanItems(docsTable).filter { it["rfc"]?.toString()?.uppercase() == key } }.getOrDefault(emptyList())
        docsDelRfc.forEach { doc ->
            doc["pk"]?.toString()?.let { pk ->
                runCatching { dynamo().deleteItem(docsTable, mapOf("pk" to pk)) }
            }
        }

        // 4. Borrar historial de trabajos en ACDAN_JOBS
        val jobsTable = env("ACDAN_JOBS", required = false, default = "ACDAN_JOBS")
        val jobsDelRfc = runCatching { dynamo().scanItems(jobsTable).filter { it["rfc"]?.toString()?.uppercase() == key } }.getOrDefault(emptyList())
        jobsDelRfc.forEach { job ->
            job["pk"]?.toString()?.let { pk ->
                runCatching { dynamo().deleteItem(jobsTable, mapOf("pk" to pk)) }
            }
        }

        // 5. Borrar archivos en ambos motores (disco + S3) vía DocStore.
        runCatching { com.acdan.sat.scripts.DocStore.borrarRfc(key) }

        return ControllerResponse(200, """{"ok":true,"rfc":"$key","secretBorrado":$secretBorrado,"docsBorrados":${docsDelRfc.size}}""")
    }

    /**
     * Actualiza la frecuencia de ejecución y estado activo/inactivo de un cliente.
     *
     * @param rfc RFC del cliente a modificar.
     * @param form Parámetros de frecuencia y estado.
     * @return [ControllerResponse] resultado del update.
     */
    fun frecuencia(rfc: String, form: FrecuenciaForm): ControllerResponse {
        val table = clientesTable()
        val item = dynamo().getItem(table, "pk", rfc.uppercase())
            ?: return ControllerResponse(404, """{"error":"NOT_FOUND"}""")
        val merged = item.toMutableMap()
        merged["frecuenciaDias"] = form.frecuenciaDias.toString()
        merged["tipos"] = form.tipos.joinToString(",")
        merged["activo"] = form.activo.toString()
        form.cfdiMensual?.let { merged["cfdiMensual"] = it.toString() }

        val ahora = Instant.now()
        val fecha = form.fechaProgramada.trim()
        if (fecha.isNotBlank()) {
            val instante = try {
                Programacion.parseFechaHora(fecha, form.horaProgramada)
            } catch (e: IllegalArgumentException) {
                return ControllerResponse(400, """{"error":"${e.message}"}""")
            }
            if (!instante.isAfter(ahora)) {
                // Permitir guardar sin mover una corrida ya vencida (el
                // scheduler la toma en el siguiente tick). Solo si la fecha y
                // hora elegidas son las mismas que ya tenía el cliente.
                val actual = item["proximoRun"]?.toString()?.let { runCatching { Instant.parse(it) }.getOrNull() }
                val misma = actual != null &&
                    Programacion.fechaLocal(actual) == Programacion.fechaLocal(instante) &&
                    Programacion.horaLocal(actual) == Programacion.horaLocal(instante)
                if (!misma) return ControllerResponse(400, """{"error":"FECHA_PASADA"}""")
            }
            merged["programacion"] = "mensual"
            merged["diaProgramacion"] = Programacion.diaDe(fecha).toString()
            merged["horaProgramacion"] = Programacion.normalizarHora(form.horaProgramada)
            merged["proximoRun"] = instante.toString()
        } else {
            val programacion = item["programacion"]?.toString().orEmpty().ifBlank { "intervalo" }
            merged["programacion"] = programacion
            if (programacion == "mensual") {
                val hora = item["horaProgramacion"]?.toString()?.takeIf { it.isNotBlank() }
                    ?: Programacion.HORA_DEFAULT
                val dia = item["diaProgramacion"]?.toString()?.toIntOrNull()
                    ?: runCatching { Instant.parse(item["proximoRun"].toString()).atZone(Programacion.zona).dayOfMonth }.getOrNull()
                    ?: ahora.atZone(Programacion.zona).dayOfMonth
                merged["horaProgramacion"] = hora
                merged["diaProgramacion"] = dia.toString()
                val actual = item["proximoRun"]?.toString()?.let { runCatching { Instant.parse(it) }.getOrNull() }
                merged["proximoRun"] = actual?.toString()
                    ?: Programacion.siguienteMensual(ahora, dia, hora).toString()
            } else {
                merged["proximoRun"] = ahora.plus(form.frecuenciaDias.toLong(), ChronoUnit.DAYS).toString()
            }
        }

        merged["updatedAt"] = ahora.toString()
        dynamo().insertItem(table, merged.mapValues { it.value.toString() })
        return ControllerResponse(200, """{"ok":true,"rfc":"${rfc.uppercase()}"}""")
    }

    /**
     * Guarda el orden en que la contadora quiere ejecutar los CFDI.
     * Solo aplica a CFDI: no cambia fechas ni adelanta clientes.
     *
     * @param payload RFCs en el orden deseado (primero = mayor prioridad).
     */
    fun ordenCfdi(payload: PrioridadCfdiRequest): ControllerResponse {
        val rfcs = payload.rfcs
            .map { it.trim().uppercase() }
            .filter { it.isNotBlank() }
            .distinct()
        if (rfcs.isEmpty()) return ControllerResponse(400, """{"error":"RFCS_REQUIRED"}""")
        if (rfcs.any { !RFC_REGEX.matches(it) }) return ControllerResponse(400, """{"error":"RFC_INVALIDO"}""")

        val table = clientesTable()
        var actualizados = 0
        rfcs.forEachIndexed { index, rfc ->
            val item = dynamo().getItem(table, "pk", rfc) ?: return@forEachIndexed
            val merged = item.toMutableMap()
            merged["ordenCfdi"] = (index + 1).toString()
            merged["updatedAt"] = Instant.now().toString()
            dynamo().insertItem(table, merged.mapValues { it.value.toString() })
            actualizados++
        }
        return ControllerResponse(200, """{"ok":true,"actualizados":$actualizados}""")
    }

    /**
     * Adelanta la próxima corrida a ahora: el tick horario la encola sin crear
     * un job inmediato (no duplica ni choca con JOB_EN_CURSO).
     */
    fun adelantar(rfc: String): ControllerResponse {
        val table = clientesTable()
        val key = rfc.trim().uppercase()
        if (key.isBlank()) return ControllerResponse(400, """{"error":"RFC_REQUIRED"}""")
        val item = dynamo().getItem(table, "pk", key)
            ?: return ControllerResponse(404, """{"error":"NOT_FOUND"}""")
        // Sin CIEC el scheduler lo saltaría: adelantar sería un "éxito" fantasma.
        if (item["tieneCiec"]?.toString() != "true")
            return ControllerResponse(409, """{"error":"SIN_CIEC"}""")
        val merged = item.toMutableMap()
        merged["proximoRun"] = Instant.now().toString()
        merged["updatedAt"] = Instant.now().toString()
        dynamo().insertItem(table, merged.mapValues { it.value.toString() })
        return ControllerResponse(200, """{"ok":true,"rfc":"$key"}""")
    }

    /**
     * Corre el CFDI de un mes cerrado para los RFC indicados (o para todos si
     * la lista viene vacía). Ignora el día configurado: es una acción manual.
     */
    fun correrCfdi(req: CorrerCfdiRequest): ControllerResponse {
        val periodo = runCatching { java.time.YearMonth.parse(req.periodo.trim()) }.getOrNull()
            ?: return ControllerResponse(400, """{"error":"PERIODO_INVALIDO"}""")
        if (periodo > CfdiStore.ultimoMesCerrado()) return ControllerResponse(400, """{"error":"MES_NO_CERRADO"}""")

        val pedidos = req.rfcs.map { it.trim().uppercase() }.filter { it.isNotBlank() }.toSet()
        val docsTable = env("ACDAN_DOCS", required = false, default = "ACDAN_DOCS")
        val completos = dynamo().scanItems(docsTable)
            .filter { it["tipo"]?.toString() == "cfdi-resumen" && it["periodo"]?.toString() == periodo.toString() && it["estado"]?.toString() == "completo" }
            .mapNotNull { it["rfc"]?.toString()?.uppercase() }.toSet()

        var encolados = 0; var ya = 0; var sinCiec = 0; var enCurso = 0; var errores = 0
        val detalle = mutableListOf<String>()
        val encoladosRfcs = mutableListOf<String>()
        val clientes = dynamo().scanItems(clientesTable())
            .filter { pedidos.isEmpty() || it["rfc"]?.toString()?.uppercase() in pedidos }
            .sortedWith(compareBy({ it["ordenCfdi"]?.toString()?.toLongOrNull() ?: Long.MAX_VALUE }, { it["rfc"]?.toString().orEmpty() }))

        for (c in clientes) {
            val rfc = c["rfc"]?.toString()?.uppercase()?.takeIf { it.isNotBlank() } ?: continue
            if (c["activo"]?.toString() == "false") continue
            if (c["cfdiMensual"]?.toString() == "false") continue
            if (c["tieneCiec"]?.toString() != "true") { sinCiec++; detalle.add("$rfc:SIN_CIEC"); continue }
            if (rfc in completos) { ya++; detalle.add("$rfc:YA_COMPLETO"); continue }
            if (req.dryRun) { encolados++; detalle.add("$rfc:CORRERIA"); continue }
            when (SatController.solicitar(SatSolicitarRequest(rfc, listOf("cfdi"), periodo.toString())).statusCode) {
                200 -> { encolados++; encoladosRfcs.add(rfc) }
                409 -> { enCurso++; detalle.add("$rfc:EN_CURSO") }
                else -> { errores++; detalle.add("$rfc:ERROR") }
            }
        }
        var corridaId = ""
        if (encolados > 0 && !req.dryRun) {
            corridaId = "corrida-" + java.time.Instant.now().toEpochMilli()
            runCatching {
                dynamo().insertItem(docsTable(), mapOf(
                    "pk" to corridaId, "tipo" to "cfdi-corrida", "periodo" to periodo.toString(),
                    "rfcs" to encoladosRfcs.joinToString(","),
                    "total" to encolados.toString(), "creadaEn" to java.time.Instant.now().toString()
                ))
            }
            runCatching { EcsScaler.ensureWorker() }
        }
        return ControllerResponse(200,
            """{"ok":true,"periodo":"$periodo","encolados":$encolados,"yaCompletos":$ya,"sinCiec":$sinCiec,"enCurso":$enCurso,"errores":$errores,"detalle":${toJsonArray(detalle.take(80))}}""")
    }
    /** Lista las últimas corridas con su avance, calculado desde los jobs. */
    fun corridas(): ControllerResponse {
        val docs = dynamo().scanItems(docsTable()).filter { it["tipo"]?.toString() == "cfdi-corrida" }
            .sortedByDescending { it["creadaEn"]?.toString().orEmpty() }.take(6)
        val jobs = dynamo().scanItems(env("ACDAN_JOBS", required = false, default = "ACDAN_JOBS"))
        val items = docs.map { doc ->
            val periodo = doc["periodo"]?.toString().orEmpty()
            val total = doc["total"]?.toString()?.toIntOrNull() ?: 0
            val rfcsCorrida = doc["rfcs"]?.toString().orEmpty().split(",")
                .map { it.trim().uppercase() }.filter { it.isNotBlank() }.toSet()
            val delMes = jobs.filter {
                it["periodo"]?.toString() == periodo &&
                    (rfcsCorrida.isEmpty() || rfcsCorrida.contains(it["rfc"]?.toString()?.uppercase()))
            }
            // Se cuenta por CLIENTE (su último trabajo), no por fila de job.
            val ultimoPorRfc = delMes
                .groupBy { it["rfc"]?.toString()?.uppercase().orEmpty() }
                .mapValues { (_, js) -> js.maxByOrNull { it["updatedAt"]?.toString().orEmpty() } }
            val listos = ultimoPorRfc.values.count { it?.get("status")?.toString() == "listo" }
            val errores = ultimoPorRfc.values.count { it?.get("status")?.toString() in setOf("error", "parcial") }
            val activos = ultimoPorRfc.values.count { it?.get("status")?.toString() in setOf("queued", "login", "captcha", "descargando", "extrayendo", "consultando_cfdi", "descargando_cfdi") }
            val fallidos = ultimoPorRfc.filterValues { it?.get("status")?.toString() in setOf("error", "parcial") }.keys.filter { it.isNotBlank() }
            val o = java.util.LinkedHashMap<String, Any>()
            o["corridaId"] = doc["pk"]?.toString().orEmpty()
            o["periodo"] = periodo
            o["creadaEn"] = doc["creadaEn"]?.toString().orEmpty()
            o["total"] = total
            o["listos"] = listos
            o["errores"] = errores
            o["enCurso"] = activos
            o["fallidos"] = fallidos
            o
        }
        val cuerpo = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
            .writeValueAsString(mapOf("ok" to true, "corridas" to items))
        return ControllerResponse(200, cuerpo)
    }

    /** Reencola los RFC que fallaron en una corrida. */
    fun reintentarCorrida(req: ReintentarRequest): ControllerResponse {
        val periodo = runCatching { java.time.YearMonth.parse(req.periodo.trim()) }.getOrNull()
            ?: return ControllerResponse(400, """{"error":"PERIODO_INVALIDO"}""")
        val rfcs = req.rfcs.map { it.trim().uppercase() }.filter { it.isNotBlank() }.distinct()
        if (rfcs.isEmpty()) return ControllerResponse(400, """{"error":"SIN_RFCS"}""")
        var encolados = 0; var errores = 0
        rfcs.forEach { rfc ->
            when (SatController.solicitar(SatSolicitarRequest(rfc, listOf("cfdi"), periodo.toString())).statusCode) {
                200 -> encolados++
                else -> errores++
            }
        }
        if (encolados > 0) runCatching { EcsScaler.ensureWorker() }
        return ControllerResponse(200, """{"ok":true,"encolados":$encolados,"errores":$errores}""")
    }
    private fun toJsonArray(list: List<String>): String =
        list.joinToString(",", "[", "]") { "\"${it.replace("\"", "'")}\"" }
}

data class ControllerResponse(val statusCode: Int, val body: String)

data class CorrerCfdiRequest(val periodo: String = "", val rfcs: List<String> = emptyList(), val dryRun: Boolean = false)
data class ReintentarRequest(val corridaId: String = "", val periodo: String = "", val rfcs: List<String> = emptyList())
