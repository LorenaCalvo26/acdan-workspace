import { Link } from 'react-router-dom'
import { CONTACTO } from '../lib/contacto'

/**
 * Aviso de privacidad.
 *
 * Todo lo que dice aquí está verificado contra la infraestructura: cifrado en
 * tránsito y en reposo, credenciales del SAT en almacén aparte, borrado
 * completo, y el único dato que se envía a un tercero (la imagen del captcha).
 * No se afirma nada que no se pueda sostener: ni certificaciones, ni auditorías,
 * ni "cumplimiento total", ni cifrado de extremo a extremo.
 */
export default function Privacidad() {
  const actualizado = '11 de diciembre de 2026'

  return (
    <div className="min-h-screen bg-hueso/40 py-10 px-4">
      <div className="max-w-3xl mx-auto">
        <Link to="/" className="inline-block text-xs font-semibold text-marino/55 hover:text-marino transition-colors mb-5">
          ← Volver
        </Link>

        <div className="card p-6 sm:p-10">
          <div className="text-[11px] font-bold uppercase tracking-[0.2em] text-marino/45">Legal</div>
          <h1 className="font-pilli text-3xl font-extrabold tracking-tight text-marino mt-2">
            Aviso de privacidad
          </h1>
          <p className="text-xs text-marino/45 mt-1">Última actualización: {actualizado}</p>

          <div className="mt-7 grid gap-7 text-sm leading-relaxed text-marino/75">
            <section>
              <h2 className="font-bold text-marino text-base mb-1.5">Quién es el responsable</h2>
              <p>
                <strong className="text-marino">ACDAN Consultores</strong> es responsable del tratamiento de los
                datos personales que se recaban en Pilli Contable. Para cualquier asunto relacionado con
                privacidad, el contacto es{' '}
                <a className="text-dorado font-semibold hover:underline" href={`mailto:${CONTACTO.email}`}>
                  {CONTACTO.email}
                </a>.
              </p>
            </section>

            <section>
              <h2 className="font-bold text-marino text-base mb-1.5">Qué datos se recaban</h2>
              <ul className="list-disc pl-5 grid gap-1">
                <li>RFC y nombre o razón social del contribuyente.</li>
                <li>Correo electrónico y, en su caso, despacho al que pertenece.</li>
                <li>Documentos fiscales descargados: Opinión de Cumplimiento 32-D, Constancia de Situación Fiscal y CFDI.</li>
                <li>La contraseña de acceso al portal del SAT.</li>
              </ul>
              <p className="mt-2">
                No se recaban datos personales sensibles en los términos de la ley. La contraseña del SAT no es
                un dato sensible, pero se trata como información confidencial reforzada.
              </p>
            </section>

            <section>
              <h2 className="font-bold text-marino text-base mb-1.5">Para qué se usan</h2>
              <p>Finalidades primarias, necesarias para el servicio:</p>
              <ul className="list-disc pl-5 grid gap-1 mt-1">
                <li>Entrar al portal del SAT con las credenciales del contribuyente y descargar sus documentos.</li>
                <li>Clasificar los CFDI por tipo y armar el paquete mensual de la cartera.</li>
                <li>Enviar avisos por correo sobre documentos listos, vencimientos y fallas de la corrida.</li>
                <li>Dar acceso al portal del cliente para consultar sus documentos.</li>
              </ul>
              <p className="mt-2">No se usan para publicidad ni se venden a terceros.</p>
            </section>

            <section>
              <h2 className="font-bold text-marino text-base mb-1.5">Con quién se comparten</h2>
              <p>Los datos no se transfieren para fines propios de terceros. Se usan proveedores que prestan servicio a Pilli:</p>
              <ul className="list-disc pl-5 grid gap-1 mt-1">
                <li>
                  <strong className="text-marino">Amazon Web Services</strong> (Estados Unidos): aloja la base de
                  datos, los documentos y las credenciales cifradas.
                </li>
                <li>
                  <strong className="text-marino">GoDaddy</strong>: envía los correos al contribuyente.
                </li>
                <li>
                  <strong className="text-marino">OpenAI</strong>: recibe <strong>únicamente la imagen del captcha</strong>{' '}
                  del SAT para poder iniciar sesión. No recibe documentos, RFC ni datos del contribuyente.
                </li>
              </ul>
            </section>

            <section>
              <h2 className="font-bold text-marino text-base mb-1.5">Cómo se protege</h2>
              <ul className="list-disc pl-5 grid gap-1">
                <li>Comunicación cifrada con TLS 1.2 o superior y redirección forzada a HTTPS.</li>
                <li>Documentos cifrados en reposo con AES-256.</li>
                <li>Base de datos cifrada con llaves administradas por AWS (KMS).</li>
                <li>Contraseña del SAT en un almacén cifrado, separada de la base de datos.</li>
                <li>Contraseñas del portal guardadas con derivación reforzada (PBKDF2-HMAC-SHA256), nunca en texto plano.</li>
                <li>Acceso al panel por usuario y rol, con bitácora de las acciones del personal.</li>
                <li>El almacenamiento de documentos no es de acceso público.</li>
              </ul>
            </section>

            <section>
              <h2 className="font-bold text-marino text-base mb-1.5">Cuánto tiempo se conserva</h2>
              <p>
                Los documentos fiscales se conservan mientras el contribuyente esté activo en la plataforma. Los
                paquetes mensuales se eliminan a los 90 días. La bitácora de acciones se conserva 24 meses.
              </p>
            </section>

            <section>
              <h2 className="font-bold text-marino text-base mb-1.5">Cómo se eliminan los datos</h2>
              <p>
                Al dar de baja a un contribuyente se borran su registro, su contraseña cifrada del SAT, sus
                documentos, su historial de corridas y sus archivos. Las copias de respaldo se conservan hasta 35
                días y después se destruyen.
              </p>
            </section>

            <section>
              <h2 className="font-bold text-marino text-base mb-1.5">Tus derechos</h2>
              <p>
                Puedes solicitar acceso, rectificación, cancelación u oposición al tratamiento de tus datos
                escribiendo a{' '}
                <a className="text-dorado font-semibold hover:underline" href={`mailto:${CONTACTO.email}`}>
                  {CONTACTO.email}
                </a>
                . La respuesta se da en un plazo máximo de 20 días hábiles.
              </p>
            </section>

            <section>
              <h2 className="font-bold text-marino text-base mb-1.5">Cambios a este aviso</h2>
              <p>
                Cualquier cambio se publica en esta misma página. La fecha de la última actualización aparece al
                inicio del documento.
              </p>
            </section>
          </div>
        </div>
      </div>
    </div>
  )
}
