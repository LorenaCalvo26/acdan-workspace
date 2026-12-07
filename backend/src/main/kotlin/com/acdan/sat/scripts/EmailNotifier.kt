package com.acdan.sat.scripts

import com.koupper.container.app
import com.koupper.os.env
import com.koupper.providers.aws.dynamo.DynamoClient
import com.koupper.providers.mailing.Sender
import com.koupper.providers.templates.TemplateProvider

/**
 * Notificaciones por email de los dictámenes, eventos del bot del SAT y formularios de contacto web.
 *
 * Reglas de Notificación:
 *  - Dictamen POSITIVO: Email estilizado de marca al cliente (si tiene email válido) + copia limpia a los admins.
 *  - Dictamen NEGATIVO / SIN RESULTADO: Email ÚNICAMENTE a los admins, para no alarmar al cliente sin previa revisión contable.
 *  - FALLO / ERROR DE EJECUCIÓN: Email ÚNICAMENTE a los admins informando la situación con el cliente.
 *  - LEAD DE CONTACTO WEB: Confirmación al prospecto y alerta inmediata a los admins con los datos.
 *
 * "Admins" = usuarios con rol ADMIN activos en ACDAN_USERS más el buzón
 * CONTACT_ADMIN_EMAIL (respaldo). Así le llega a quien realmente usa Pilli,
 * no a una dirección fija que nadie revisa.
 *
 * El HTML vive en `src/main/resources/templates/` (un archivo por correo) y se resuelve con el
 * TemplateProvider de Koupper (marcadores `{{ nombre }}`). Aquí solo se
 * calculan los valores y se envían.
 */
data class Marca(val nombre: String = "", val logoUrl: String = "")

object EmailNotifier {
    private const val TEXTO_PIE = "\n<div style=\"font-family:Helvetica,Arial,sans-serif;font-size:11px;color:#5A6B7E;margin-top:6px;\">Tecnología: <strong style=\"color:#0F2A44;\">Pilli Contable</strong></div>"


    private const val COLOR_POSITIVO = "#0F9D6A"
    private const val COLOR_NEGATIVO = "#C0392B"

    /** GIF transparente de 1x1: evita el icono de imagen rota si falta el logo. */
    private const val PIXEL = "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7"

    private fun adminEmail() = env("CONTACT_ADMIN_EMAIL", required = false, default = "contador@acdanconsultores.mx")

    /** Buzones admin reales: ADMIN activos de ACDAN_USERS + buzón de respaldo (sin duplicados). */
    /**
     * Buzones que deben recibir los avisos del sistema: el correo fijo del
     * responsable (CONTACT_ADMIN_EMAIL) más los usuarios ADMIN activos.
     *
     * Se expone para que el paquete mensual use exactamente la misma lista: la
     * cuenta de login (admin@acdan.mx) no es un buzón real y no debe ser la
     * única destinataria.
     */
    fun destinatariosAdmin(): List<String> = adminEmails()

    private fun adminEmails(): List<String> {
        val fijos = adminEmail().trim().lowercase().takeIf { esEmail(it) }?.let { listOf(it) } ?: emptyList()
        val deTabla = runCatching {
            val tabla = env("ACDAN_USERS", required = false, default = "ACDAN_USERS")
            app.getInstance(DynamoClient::class).scanItems(tabla)
                .filter { it["rol"]?.toString()?.uppercase() == "ADMIN" && it["status"]?.toString() == "active" }
                .mapNotNull { it["email"]?.toString()?.trim()?.lowercase()?.takeIf { e -> esEmail(e) } }
        }.getOrDefault(emptyList())
        return (deTabla + fijos).distinct()
    }

    private fun logoUrl() = env("BRAND_LOGO_URL", required = false, default = "")
    private fun acdanLogoUrl() = env("ACDAN_LOGO_URL", required = false, default = "")
    private fun activo() = !env("NOTIFICAR_EMAILS", required = false, default = "true").equals("false", true)
    private fun esEmail(e: String) = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$").matches(e.trim())

    // ------------------------------------------------------------------ plantillas

    /**
     * Carga una plantilla del classpath y reemplaza los marcadores `{{ clave }}`.
     * Si al final queda algún marcador sin resolver, lo reporta en el log: es
     * preferible un correo con un hueco a que se envíe con literatura `{{ }}`.
     */
    private fun plantilla(nombre: String, vars: Map<String, String>): String {
        val html = runCatching {
            app.getInstance(TemplateProvider::class).load("templates/$nombre", vars)
        }.getOrElse {
            println("[email] no se pudo cargar la plantilla $nombre: ${it.message}")
            return ""
        }
        val pendientes = Regex("\\{\\{\\s*([A-Za-z0-9_]+)\\s*}}")
            .findAll(html).map { it.groupValues[1] }.toSet()
        if (pendientes.isNotEmpty()) {
            println("[email] plantilla $nombre con marcadores sin resolver: $pendientes")
        }
        return html
    }

    /** Marcas comunes a todos los correos. */
    private fun marcas(): Map<String, String> = mapOf(
        "logoAcdan" to acdanLogoUrl().trim().ifBlank { PIXEL },
        "logoPilli" to logoUrl().trim().ifBlank { PIXEL }
    )

    // ------------------------------------------------------------------ notificaciones

    /** Notifica el resultado del dictamen (Opinión de Cumplimiento 32-D). */
    fun notificarDictamen(
        emailCliente: String,
        nombreCliente: String,
        rfc: String,
        folio: String,
        fecha: String,
        sentido: String,
        ligaPortal: String = ""
    ) {
        if (!activo()) return
        val positivo = sentido.equals("positivo", ignoreCase = true)
        val estado = when {
            positivo -> "POSITIVO"
            sentido.equals("negativo", ignoreCase = true) -> "NEGATIVO"
            sentido.isBlank() -> "SIN RESULTADO"
            else -> sentido.trim().uppercase()
        }

        // 1) Contribuyente: SOLO si es POSITIVO y tiene correo válido.
        if (positivo && emailCliente.isNotBlank() && esEmail(emailCliente)) {
            val saludo = saludoPara(nombreCliente, rfc)
            enviar(
                emailCliente.trim(),
                "¡Buenas noticias, $saludo! Tu opinión fiscal está al corriente",
                plantilla(
                    "cliente-opinion-positiva.html",
                    marcas() + mapOf(
                        "saludo" to esc(saludo),
                        "rfc" to esc(rfc),
                        "folio" to esc(folio),
                        "fecha" to esc(fecha),
                        "ligaPortal" to esc(ligaPortal.ifBlank { ligaPortal(rfc) })
                    )
                )
            )
        }

        // 2) Admins: SIEMPRE reciben el reporte limpio.
        val asuntoAdmin = if (positivo) "[Pilli] Dictamen POSITIVO — $rfc" else "[ALERT Pilli] Dictamen $estado — $rfc"
        enviarATodos(
            adminEmails(),
            asuntoAdmin,
            plantilla(
                "admin-dictamen.html",
                marcas() + mapOf(
                    "estado" to esc(estado),
                    "colorEstado" to if (positivo) COLOR_POSITIVO else COLOR_NEGATIVO,
                    "nombre" to esc(nombreCliente),
                    "rfc" to esc(rfc),
                    "folio" to esc(folio),
                    "fecha" to esc(fecha)
                )
            )
        )
    }

    /** Notifica fallos de ejecución, errores de captcha o situaciones especiales únicamente a los admins. */
    fun notificarFallo(
        rfc: String,
        nombreCliente: String,
        errorMensaje: String
    ) {
        if (!activo()) return
        enviarATodos(
            adminEmails(),
            "[ATENCIÓN Pilli] Error al consultar RFC $rfc",
            plantilla(
                "admin-fallo.html",
                marcas() + mapOf(
                    "rfc" to esc(rfc),
                    "nombre" to esc(nombreCliente),
                    "error" to esc(errorMensaje)
                )
            )
        )
    }

    /**
     * Aviso interno cuando el robot lleva horas sin completar una sola corrida.
     * Va solo a los administradores: es un problema de operación, no del cliente.
     */
    fun notificarBotDetenido(vencidos: Int, ultimaVez: String, horas: Long) {
        if (!activo()) return
        enviarATodos(
            adminEmails(),
            "[ATENCIÓN Pilli] El robot no ha corrido en $horas h",
            plantilla(
                "admin-bot-detencion.html",
                marcas() + mapOf(
                    "vencidos" to vencidos.toString(),
                    "ultimaVez" to esc(ultimaVez),
                    "horas" to horas.toString()
                )
            )
        )
    }

    /** Procesa la solicitud del formulario de contacto del sitio web institucional. */
    fun notificarLeadContacto(
        nombre: String,
        email: String,
        telefono: String?,
        rfc: String?,
        interes: String?,
        mensaje: String
    ) {
        if (!activo()) return

        // 1) Acuse de recibo de marca al prospecto
        if (email.isNotBlank() && esEmail(email)) {
            val saludo = saludoPara(nombre)
            enviar(
                email.trim(),
                "Hemos recibido tu mensaje — ACDAN Consultores",
                plantilla("cliente-lead.html", marcas() + mapOf("saludo" to esc(saludo)))
            )
        }

        // 2) Notificación inmediata al equipo Admin/Contable
        val motivo = interes?.ifBlank { "Información general" } ?: "Información general"
        enviarATodos(
            adminEmails(),
            "[NUEVO LEAD WEB] $motivo — ${nombre.trim()}",
            plantilla(
                "admin-lead.html",
                marcas() + mapOf(
                    "nombre" to esc(nombre.trim()),
                    "email" to esc(email.trim()),
                    "telefono" to esc(telefono?.ifBlank { "—" } ?: "—"),
                    "rfc" to esc(rfc?.ifBlank { "—" } ?: "—"),
                    "interes" to esc(motivo),
                    "mensaje" to esc(mensaje.trim())
                )
            )
        )
    }

    /**
     * Bienvenida con acceso al portal: liga + código de un solo uso visual.
     * Se envía al generar (o regenerar) el código, si el cliente tiene email.
     */
    /**
     * Marca del despacho para el encabezado de colaboración.
     * Con logo, se usa el logo. Sin logo, NO se cae al de Pilli: se muestra el
     * nombre como wordmark, para que el despacho conserve su protagonismo.
     */
    private fun marcaDespacho(logoDespacho: String, nombreDespacho: String): String =
        if (logoDespacho.isNotBlank()) {
            "<img src=\"" + logoDespacho.trim() + "\" alt=\"" + esc(nombreDespacho) +
                "\" height=\"52\" style=\"display:block;border:0;height:52px;width:auto;max-width:160px;margin-left:auto;\"/>"
        } else {
            "<div style=\"font-family:Helvetica,Arial,sans-serif;font-size:20px;font-weight:800;color:#0F2A44;line-height:1.15;text-align:right;\">" +
                esc(nombreDespacho) + "</div>"
        }

    /**
     * Aviso del paquete mensual: solo la liga, nunca el archivo adjunto.
     * Va con la marca del despacho y Pilli al pie como tecnologia.
     */
    fun notificarPaquete(
        para: String,
        nombreDespacho: String,
        logoDespacho: String,
        periodo: java.time.YearMonth,
        clientes: Int,
        archivos: Int,
        bytes: Long,
        liga: String,
        caduca: String,
        nota: String = "",
        /** Clientes que quedaron fuera por credencial rechazada, para que se vea. */
        pendientes: String = ""
    ) {
        if (!activo()) return
        if (para.isBlank() || !esEmail(para)) return
        val meses = listOf("Enero","Febrero","Marzo","Abril","Mayo","Junio","Julio","Agosto","Septiembre","Octubre","Noviembre","Diciembre")
        val periodoLargo = "${meses[periodo.monthValue - 1]} ${periodo.year}"
        val tamano = if (bytes >= 1024L * 1024L) String.format("%.1f MB", bytes / 1024.0 / 1024.0)
                     else String.format("%.0f KB", bytes / 1024.0)
        enviar(
            para.trim(),
            "Paquete de $periodoLargo: ${clientes} cliente(s)",
            plantilla(
                "paquete-mensual.html",
                marcas() + mapOf(
                    "nombreDespacho" to esc(nombreDespacho),
                    "logoDespacho" to logoUrl().ifBlank { PIXEL },
                    "marcaDespacho" to marcaDespacho(logoDespacho, nombreDespacho),
                    "periodoLargo" to esc(periodoLargo),
                    "clientes" to esc(clientes.toString()),
                    "archivos" to esc(archivos.toString()),
                    "tamano" to esc(tamano),
                    "liga" to liga,
                    "caduca" to esc(caduca),
                    "nota" to nota,
                    "pendientes" to pendientes
                )
            )
        )
    }

    /**
     * Bienvenida al despacho: es el correo donde Pilli se presenta como la
     * tecnologia que acaba de contratar. Va con su logo y su nombre arriba.
     */
    fun notificarBienvenidaDespacho(
        emailDespacho: String,
        nombreDespacho: String,
        logoDespacho: String
    ) {
        if (!activo()) return
        if (emailDespacho.isBlank() || !esEmail(emailDespacho)) return
        val base = env("PORTAL_BASE_URL", required = false, default = "").trimEnd('/')
        enviar(
            emailDespacho.trim(),
            "Bienvenido a Pilli, $nombreDespacho",
            plantilla(
                "despacho-bienvenida.html",
                marcas() + mapOf(
                    "saludo" to esc(nombreDespacho),
                    "nombreDespacho" to esc(nombreDespacho),
                    "logoDespacho" to logoUrl().ifBlank { PIXEL },
                    "marcaDespacho" to marcaDespacho(logoDespacho, nombreDespacho),
                    "ligaPortal" to base,
                    "emailDespacho" to esc(emailDespacho)
                )
            )
        )
    }

    /**
     * Bienvenida al portal del cliente. Si el cliente pertenece a un despacho,
     * el correo sale con la marca del despacho y Pilli solo como tecnologia.
     */
    fun notificarBienvenida(
        emailCliente: String,
        nombreCliente: String,
        rfc: String,
        codigo: String,
        ligaPortal: String,
        marca: Marca = Marca()
    ) {
        if (!activo()) return
        if (emailCliente.isBlank() || !esEmail(emailCliente)) return
        val acdanLogo = acdanLogoUrl().ifBlank { PIXEL }
        val pilliLogo = logoUrl().ifBlank { PIXEL }
        val principalEsPilli = marca.nombre.isNotBlank() && marca.logoUrl.isBlank()
        val logoPrincipal = when {
            marca.nombre.isBlank() -> acdanLogo
            marca.logoUrl.isNotBlank() -> marca.logoUrl
            else -> pilliLogo
        }
        val saludo = saludoPara(nombreCliente, rfc)
        val asunto = "Tu portal fiscal ya está activo, $saludo"
        val cuerpo = plantilla(
                "cliente-bienvenida.html",
                marcas() + mapOf(
                    "saludo" to esc(saludo),
                    "rfc" to esc(rfc),
                    "codigo" to esc(codigo),
                    "ligaPortal" to esc(ligaPortal.ifBlank { ligaPortal(rfc) }),
                    "marcaNombre" to esc(marca.nombre.ifBlank { "ACDAN Consultores" }),
                    // Individual (sin despacho): marca ACDAN. Despacho sin logo: Pilli.
                    "logoPrincipal" to logoPrincipal,
                    // Si el principal ya es Pilli, el pie va solo con texto para no duplicar.
                    "pieMarca" to (
                        if (principalEsPilli) TEXTO_PIE
                        else "<img src=\"" + esc(logoUrl().ifBlank { PIXEL }) + "\" alt=\"Pilli\" width=\"44\" style=\"display:block;border:0;max-width:44px;height:auto;margin:0 auto;\"/>" + TEXTO_PIE
                    )
                )
            )

        enviar(emailCliente.trim(), asunto, cuerpo, "bienvenida", rfc)
    }

    /** Aviso al equipo: hay mensajes en la cola y ningún worker los está tomando. */
    fun notificarColaAtorada(pendientes: Int) {
        if (!activo()) return
        enviarATodos(
            adminEmails(),
            "[ATENCIÓN Pilli] La cola quedó atorada con $pendientes mensaje(s)",
            plantilla(
                "admin-fallo.html",
                marcas() + mapOf(
                    "rfc" to "COLA",
                    "nombre" to "Trabajos en espera",
                    "error" to "Hay $pendientes trabajo(s) en la cola y ninguna tarea los está tomando. Se intentó encender un worker; si el aviso se repite, revisa ECS.",
                    "fecha" to java.time.LocalDate.now().toString()
                )
            ),
            "cola-atorada",
            "COLA"
        )
    }

    /**
     * Aviso de vencimiento próximo (0 a 7 días). Solo se manda cuando la
     * opinión es positiva: avisa que hay que renovarla. Con una negativa no
     * existe nada que vencer y el contribuyente no debe recibir ese correo.
     */
    fun notificarVencimiento(
        emailCliente: String,
        nombreCliente: String,
        rfc: String,
        dias: Long,
        fechaVence: String
    ) {
        if (!activo()) return
        if (emailCliente.isBlank() || !esEmail(emailCliente)) return
        val saludo = saludoPara(nombreCliente, rfc)
        val cuando = when {
            dias <= 0 -> "Vence hoy"
            dias == 1L -> "Vence mañana"
            else -> "Vence en $dias días"
        }
        enviar(
            emailCliente.trim(),
            "$cuando tu Opinión de cumplimiento — $rfc",
            plantilla(
                "cliente-vencimiento.html",
                marcas() + mapOf(
                    "saludo" to esc(saludo),
                    "rfc" to esc(rfc),
                    "cuando" to esc(cuando),
                    "cuandoBaja" to esc(cuando.replaceFirstChar { it.lowercase() }),
                    "fechaVence" to esc(fechaVence),
                    "ligaPortal" to esc(ligaPortal(rfc))
                )
            )
        )
    }

    /** Bienvenida a personal nuevo: sin contraseña (esa va por otro canal). */
    fun notificarBienvenidaStaff(
        emailDestino: String,
        nombre: String,
        loginUrl: String = ligaLogin(),
        rol: String = "OPERADOR",
        clave: String = ""
    ) {
        if (!activo()) return
        if (emailDestino.isBlank() || !esEmail(emailDestino)) return
        val saludo = saludoPara(nombre)
        val rolTxt = rol.trim().uppercase().ifBlank { "OPERADOR" }
        val quePuedes = if (rolTxt == "ADMIN")
            "Como <strong>Admin</strong> puedes ver el dashboard, gestionar clientes y crear usuarios."
        else
            "Como <strong>Operador</strong> puedes ver el dashboard y gestionar clientes."
        enviar(
            emailDestino.trim(),
            "Bienvenido a Pilli, $saludo",
            plantilla(
                "staff-bienvenida.html",
                marcas() + mapOf(
                    "clave" to esc(clave),
                    "saludo" to esc(saludo),
                    "email" to esc(emailDestino.trim()),
                    "loginUrl" to esc(loginUrl),
                    "rol" to esc(rolTxt),
                    "quePuedes" to quePuedes
                )
            )
        )
    }

    // ------------------------------------------------------------------ utilidades

    private fun portalBase() = env("PORTAL_BASE_URL", required = false, default = "http://localhost:5174")

    private fun appBase(): String {
        val app = env("APP_BASE_URL", required = false, default = "").trim()
        return if (app.isNotBlank()) app else portalBase()
    }

    /** Liga pública del portal de un RFC (misma forma que el front). */
    fun ligaPortal(rfc: String) = portalBase().trimEnd('/') + "/c/" + rfc.trim().uppercase()

    /** Liga de ingreso al dashboard interno (/login). */
    fun ligaLogin() = appBase().trimEnd('/') + "/login"

    private fun enviar(
        to: String,
        asunto: String,
        html: String,
        tipo: String = "correo",
        rfc: String = "",
        copia: Boolean = false
    ) {
        if (html.isBlank()) {
            println("[email] sin contenido para $to :: $asunto")
            com.acdan.sat.scripts.EnvioLog.registrar(tipo, to, asunto, rfc, copia, false, "sin contenido")
            return
        }
        runCatching {
            val sender = app.getInstance(Sender::class)
            val armado = sender.sendTo(to).subject(asunto).withContent(html, "text/html")
            // El remitente visible se puede separar de la cuenta que autentica.
            // Así se puede enviar como un buzón que SÍ recibe respuestas sin
            // cambiar la cuenta del proveedor (MAIL_USERNAME).
            val desde = env("MAIL_FROM_ADDRESS", required = false, default = "").trim()
            if (desde.isNotBlank()) {
                val nombre = env("EMAIL_FROM_NAME", required = false, default = "Pilli Contable").trim()
                armado.from(desde, nombre).send()
            } else {
                armado.send()
            }
            println("[email] enviado a $to :: $asunto")
            com.acdan.sat.scripts.EnvioLog.registrar(tipo, to, asunto, rfc, copia, true)
        }.onFailure {
            println("[email] ERROR al enviar a $to :: ${it.message}")
            com.acdan.sat.scripts.EnvioLog.registrar(tipo, to, asunto, rfc, copia, false, it.message.orEmpty())
        }
    }

    /** Abanico a los admins: uno por buzón para no exponer direcciones entre sí. */
    private fun enviarATodos(
        destinatarios: List<String>,
        asunto: String,
        html: String,
        tipo: String = "admin",
        rfc: String = ""
    ) {
        if (destinatarios.isEmpty()) {
            println("[email] SIN DESTINATARIOS ADMIN :: $asunto")
            com.acdan.sat.scripts.EnvioLog.registrar(tipo, "(sin destinatarios)", asunto, rfc, false, false, "sin admins")
            return
        }
        destinatarios.forEach { enviar(it, asunto, html, tipo, rfc) }
    }

    /**
     * Palabras que delatan a una empresa o institución. Con estas, saludar por
     * el primer nombre queda absurdo: "¡Buenas noticias, Escuela!".
     */
    private val MARCAS_EMPRESA = listOf(
        "SA DE CV", "S.A. DE C.V", "S DE RL", "S. DE R.L", "SAPI", "S.A.P.I", "SOFOM", " SC",
        "ESCUELA", "COLEGIO", "ACADEMIA", "INSTITUTO", "UNIVERSIDAD", "GRUPO", "CORPORATIVO",
        "EDITORIAL", "EDICIONES", "CONSULTORES", "SERVICIOS", "CONSTRUCTORA", "COMERCIALIZADORA",
        "FUNDACION", "ASOCIACION", "GOBIERNO", "MUNICIPIO", "DESPACHO", "NOTARIA", "HOSPITAL"
    )

    /**
     * Saludo para el correo.
     *
     * Persona física: su nombre de pila ("Juan").
     * Persona moral o institución: "estimado contribuyente", que nunca queda
     * mal y evita saludar a una escuela por su primer nombre.
     */
    private fun saludoPara(nombre: String, rfc: String = ""): String {
        val limpio = nombre.trim()
        if (limpio.isBlank()) return "estimado contribuyente"
        val mayus = limpio.uppercase()
        val esMoral = rfc.trim().length == 12 || MARCAS_EMPRESA.any { mayus.contains(it) }
        if (esMoral) return "estimado contribuyente"
        return nombreCorto(limpio)
    }

    private fun nombreCorto(nombre: String): String {
        val n = nombre.trim()
        if (n.isBlank()) return "contribuyente"
        val primer = n.split(Regex("\\s+")).firstOrNull { it.length > 1 } ?: n
        return primer.substring(0, 1).uppercase() + primer.substring(1).lowercase()
    }

    private fun esc(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}