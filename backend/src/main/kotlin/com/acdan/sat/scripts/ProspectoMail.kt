package com.acdan.sat.scripts

import com.koupper.container.app
import com.koupper.os.env
import com.koupper.providers.templates.TemplateProvider
import jakarta.mail.Authenticator
import jakarta.mail.Message
import jakarta.mail.PasswordAuthentication
import jakarta.mail.Session
import jakarta.mail.Transport
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import java.util.Properties

/**
 * Correo de tarifas para prospector de despachos.
 *
 * Sale de la cuenta de Pilli (que es la que tiene DKIM que pasa), con el
 * nombre visible de ACDAN Consultores. Como ese buzón no recibe, la cabecera
 * **Reply-To** apunta a lcalvo@ para que la respuesta le llegue a la contadora
 * y no rebote.
 *
 * Se manda con jakarta.mail directo porque el envío normal del sistema no
 * permite Reply-To.
 */
object ProspectoMail {
    private const val MARCA = "ACDAN Consultores"   // nombre visible del remitente
    private const val PRODUCTO = "Pilli Contable"
    private const val ASUNTO = "Tarifas de Pilli Contable para tu despacho"

    private fun esEmail(e: String) = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$").matches(e.trim())

    private fun esc(s: String) = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    /**
     * Manda el correo a un prospecto. Devuelve `true` si salió.
     * Registra el intento en la bitácora de envíos.
     */
    fun enviar(para: String, nombre: String, bajaUrl: String): Boolean {
        val correo = para.trim()
        if (!esEmail(correo)) return false
        if (env("NOTIFICAR_EMAILS", required = false, default = "true").equals("false", true)) return false

        val saludo = if (nombre.trim().isBlank()) "Buen día:" else "Buen día, ${nombre.trim()}:"
        val html = runCatching {
            app.getInstance(TemplateProvider::class).load(
                "templates/prospecto-tarifas.html",
                mapOf("saludo" to esc(saludo), "marca" to esc(PRODUCTO), "baja" to bajaUrl)
            )
        }.getOrNull() ?: run {
            println("[prospecto] no se pudo cargar la plantilla prospecto-tarifas.html")
            return false
        }

        return runCatching {
            val host = env("MAIL_HOST", required = false, default = "")
            val puerto = env("MAIL_PORT", required = false, default = "587")
            val usuario = env("MAIL_USERNAME", required = false, default = "")
            val clave = env("MAIL_PASSWORD", required = false, default = "")
            if (host.isBlank() || usuario.isBlank()) error("SMTP sin configurar")

            val props = Properties().apply {
                put("mail.smtp.host", host)
                put("mail.smtp.port", puerto)
                put("mail.smtp.auth", "true")
                put("mail.smtp.starttls.enable", "true")
                put("mail.smtp.starttls.required", "true")
            }
            val sesion = Session.getInstance(props, object : Authenticator() {
                override fun getPasswordAuthentication() = PasswordAuthentication(usuario, clave)
            })

            val respuesta = env("CONTACT_ADMIN_EMAIL", required = false, default = "").trim()
            val msg = MimeMessage(sesion)
            msg.setFrom(InternetAddress(usuario, MARCA, "UTF-8"))
            if (respuesta.isNotBlank()) {
                msg.setReplyTo(arrayOf(InternetAddress(respuesta, MARCA, "UTF-8")))
            }
            msg.setRecipient(Message.RecipientType.TO, InternetAddress(correo, true))
            msg.setSubject(ASUNTO, "UTF-8")
            msg.setContent(html, "text/html; charset=UTF-8")
            Transport.send(msg)

            EnvioLog.registrar("prospecto", correo, ASUNTO, rfc = "", ok = true)
            println("[prospecto] enviado a $correo")
            true
        }.onFailure {
            println("[prospecto] ERROR al enviar a $correo: ${it.message}")
            EnvioLog.registrar("prospecto", correo, ASUNTO, rfc = "", ok = false, error = it.message.orEmpty())
            false
        }.getOrDefault(false)
    }
}
