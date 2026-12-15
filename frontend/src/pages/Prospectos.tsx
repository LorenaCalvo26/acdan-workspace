import { useEffect, useState } from 'react'
import * as XLSX from 'xlsx'
import { useAuth } from '../lib/auth'
import { api } from '../lib/api'
import { Spinner, Alert, Seccion, PageHeader, Vacio } from '../components/ui'

type Prospecto = {
  email: string
  nombre?: string
  despacho?: string
  telefono?: string
  estado?: string
  error?: string
  baja?: string
  enviadoEn?: string
  createdAt?: string
}

const RE_MAIL = /^[^\s@]+@[^\s@]+\.[^\s@]{2,}$/

/** Encabezado normalizado: sin acentos, minúsculas, solo letras y números. */
const norm = (k: string) =>
  String(k || '').normalize('NFD').replace(/[\u0300-\u036f]/g, '').toLowerCase().replace(/[^a-z0-9]/g, '')

/**
 * Busca el valor de una columna. Primero por nombre exacto y luego por
 * coincidencia: así "Nombre del contacto" o "Correo electrónico" también entran.
 */
const coger = (fila: Record<string, any>, exactos: string[], contiene: string[]) => {
  for (const k of exactos) {
    if (fila[k] !== undefined && fila[k] !== null && String(fila[k]).trim() !== '') return fila[k]
  }
  for (const k of Object.keys(fila)) {
    if (contiene.some(c => k.includes(c)) && fila[k] !== undefined && String(fila[k]).trim() !== '') return fila[k]
  }
  return ''
}

const digitosTelefono = (t: string) => t.replace(/\D/g, '').length

export default function Prospectos() {
  const { jwt, user } = useAuth()
  const tok = jwt || ''
  const [lista, setLista] = useState<Prospecto[]>([])
  const [cargando, setCargando] = useState(true)
  const [msg, setMsg] = useState<{ txt: string; bad?: boolean } | null>(null)
  const [guardando, setGuardando] = useState(false)

  const [email, setEmail] = useState('')
  const [nombre, setNombre] = useState('')
  const [despacho, setDespacho] = useState('')
  const [telefono, setTelefono] = useState('')

  async function cargar() {
    const r: any = await api('/prospectos/listar', {
      method: 'POST',
      body: JSON.stringify({ token: tok })
    })
    setLista(Array.isArray(r) ? r : (r?.items || []))
    setCargando(false)
  }

  useEffect(() => { cargar() }, [])

  if (user?.rol !== 'ADMIN') {
    return (
      <div className="card p-6 anim-in">
        <Alert variant="warning" titulo="Acceso restringido">
          Solo el administrador puede dar de alta prospectos.
        </Alert>
      </div>
    )
  }

  async function guardar() {
    const correo = email.trim().toLowerCase()
    if (!RE_MAIL.test(correo)) { setMsg({ txt: 'Escribe un correo válido.', bad: true }); return }
    const tel = telefono.trim()
    if (tel && (digitosTelefono(tel) < 10 || digitosTelefono(tel) > 15)) {
      setMsg({ txt: 'Ese teléfono no sirve: deben ser entre 10 y 15 dígitos.', bad: true }); return
    }
    setGuardando(true); setMsg(null)
    try {
      const r: any = await api('/prospectos/guardar', {
        method: 'POST',
        body: JSON.stringify({ token: tok, email: correo, nombre, despacho, telefono })
      })
      if (!r?.ok) {
        const mapa: Record<string, string> = {
          EMAIL_INVALIDO: 'Ese correo no es válido.',
          TELEFONO_INVALIDO: 'Ese teléfono no sirve: deben ser entre 10 y 15 dígitos.',
          DADO_DE_BAJA: 'Ese prospecto pidió la baja; no se le vuelve a escribir.'
        }
        throw new Error(mapa[r?.error] || r?.error || 'No se pudo guardar')
      }
      setMsg({
        txt: r.estado === 'enviado' ? `Correo enviado a ${correo}.` : `Guardado ${correo}, pero el correo no salió.`
      })
      setEmail(''); setNombre(''); setDespacho(''); setTelefono('')
      await cargar()
    } catch (e: any) {
      setMsg({ txt: e?.message || 'No se pudo guardar', bad: true })
    } finally {
      setGuardando(false)
    }
  }

  async function reenviar(correo: string) {
    setGuardando(true); setMsg(null)
    try {
      const r: any = await api('/prospectos/reenviar', {
        method: 'POST',
        body: JSON.stringify({ token: tok, email: correo })
      })
      setMsg(r?.ok ? { txt: `Reenviado a ${correo}.` } : { txt: r?.error || 'No se pudo reenviar', bad: true })
      await cargar()
    } catch (e: any) {
      setMsg({ txt: e?.message || 'No se pudo reenviar', bad: true })
    } finally { setGuardando(false) }
  }

  async function subirExcel(e: React.ChangeEvent<HTMLInputElement>) {
    const f = e.target.files?.[0]
    if (!f) return
    setGuardando(true); setMsg(null)
    try {
      const buf = await f.arrayBuffer()
      const wb = XLSX.read(new Uint8Array(buf), { cellDates: false })
      const rows = XLSX.utils.sheet_to_json<any>(wb.Sheets[wb.SheetNames[0]], { raw: true })
      const conCorreo = rows.map((raw: any) => {
        const n: Record<string, any> = {}
        Object.keys(raw).forEach(k => { n[norm(k)] = raw[k] })
        return {
          email: String(coger(n, ['email', 'correo', 'correoelectronico', 'mail'], ['correo', 'email', 'mail'])).trim(),
          nombre: String(coger(n, ['nombre', 'nombrecontacto', 'contacto'], ['nombre', 'contacto'])).trim(),
          despacho: String(coger(n, ['despacho', 'despachocontable', 'empresa', 'negocio'], ['despacho', 'empresa', 'negocio'])).trim(),
          telefono: String(coger(n, ['telefono', 'tel', 'celular', 'whatsapp', 'movil'], ['telefono', 'celular', 'whatsapp', 'movil'])).trim()
        }
      })
      const filas = conCorreo.filter(x => x.email)
      const sinCorreo = conCorreo.length - filas.length

      if (filas.length === 0) throw new Error('No encontré correos en el archivo. La columna debe llamarse Email o Correo.')
      if (filas.length > 500) throw new Error('El archivo trae más de 500 correos. Súbelo en partes.')

      const r: any = await api('/prospectos/bulk', {
        method: 'POST',
        body: JSON.stringify({ token: tok, rows: filas })
      })
      const nEnv = Number(r?.enviados ?? 0);
      const nRep = Number(r?.repetidos ?? 0);
      const nErr = Number(r?.errores ?? 0);
      const partes: string[] = [];
      if (nEnv) partes.push(`${nEnv} correo(s) enviados`);
      if (nRep) partes.push(`${nRep} ya tenían correo, no se les reenvió`);
      if (nErr) partes.push(`${nErr} con problema`);
      if (sinCorreo) partes.push(`${sinCorreo} fila(s) sin correo se ignoraron`);
      const detalle = Array.isArray(r?.detalle) && r.detalle.length
        ? ` ${r.detalle.slice(0, 5).join(' · ')}`
        : '';
      setMsg({
        txt: (partes.join(', ') || 'No había correos que mandar') + '.' + detalle,
        bad: nErr > 0
      })
      await cargar()
    } catch (err: any) {
      setMsg({ txt: err?.message || 'No se pudo procesar el archivo', bad: true })
    } finally {
      setGuardando(false)
      e.target.value = ''
    }
  }

  const enviados = lista.filter(p => p.estado === 'enviado').length
  const bajas = lista.filter(p => p.baja === 'true').length

  return (
    <div className="grid gap-5">
      <PageHeader
        titulo="Prospectos"
        desc="Correos comerciales de ACDAN. Al dar de alta un prospecto se le manda el correo de tarifas una sola vez."
      />

      <Seccion titulo="Alta de prospecto" desc="Uno por uno o por Excel">
        <div className="px-6 py-5 grid gap-3 sm:grid-cols-2">
          <div>
            <label className="label" htmlFor="pr-email">Correo *</label>
            <input id="pr-email" className="input" type="email" placeholder="contacto@despacho.mx"
                   value={email} onChange={e => setEmail(e.target.value)} />
          </div>
          <div>
            <label className="label" htmlFor="pr-nombre">Nombre del contacto</label>
            <input id="pr-nombre" className="input" placeholder="Nombre" value={nombre} onChange={e => setNombre(e.target.value)} />
          </div>
          <div>
            <label className="label" htmlFor="pr-despacho">Despacho</label>
            <input id="pr-despacho" className="input" placeholder="Nombre del despacho" value={despacho} onChange={e => setDespacho(e.target.value)} />
          </div>
          <div>
            <label className="label" htmlFor="pr-tel">Teléfono (opcional)</label>
            <input id="pr-tel" className="input" placeholder="+52 …" value={telefono} onChange={e => setTelefono(e.target.value)} />
          </div>
          <div className="sm:col-span-2 flex flex-wrap items-center gap-3">
            <button className="btn-gold btn-sm" onClick={guardar} disabled={guardando}>
              {guardando ? <><Spinner small /> Enviando…</> : 'Guardar y enviar tarifas'}
            </button>
            <label className="btn-ghost btn-sm cursor-pointer">
              Cargar Excel
              <input type="file" accept=".xlsx,.xls,.csv" className="hidden" onChange={subirExcel} disabled={guardando} />
            </label>
            <span className="text-[11px] text-marino/45">
              Lee la primera hoja. Columnas: Email/Correo, Nombre/Contacto, Despacho/Empresa, Teléfono/Celular.
            </span>
          </div>
        </div>
      </Seccion>

      {msg && (
        <Alert variant={msg.bad ? 'danger' : 'success'} onClose={() => setMsg(null)}>{msg.txt}</Alert>
      )}

      <Seccion
        titulo="Prospectos"
        desc={`${lista.length} registrados · ${enviados} con correo enviado${bajas ? ` · ${bajas} de baja` : ''}`}
      >
        {cargando ? (
          <div className="px-6 py-8"><Spinner /></div>
        ) : lista.length === 0 ? (
          <Vacio titulo="Sin prospectos" hint="Da de alta el primero arriba." />
        ) : (
          <div className="divide-y divide-line/60">
            {lista.map(p => (
              <div key={p.email} className="px-6 py-3 flex items-start gap-3">
                <span className={`mt-1.5 w-2 h-2 rounded-full shrink-0 ${
                  p.baja === 'true' ? 'bg-marino/25' : p.estado === 'enviado' ? 'bg-emerald-500' : 'bg-red-500'
                }`} />
                <div className="min-w-0 flex-1">
                  <div className="text-sm font-semibold text-marino truncate">{p.email}</div>
                  <div className="text-[11px] text-marino/55 truncate">
                    {[p.nombre, p.despacho].filter(Boolean).join(' · ') || 'sin nombre'}
                    {p.baja === 'true' && ' · pidió la baja'}
                    {p.estado === 'error' && ` · ${p.error || 'no salió'}`}
                  </div>
                </div>
                {p.baja !== 'true' && (
                  <button className="btn-ghost btn-sm shrink-0" onClick={() => reenviar(p.email)} disabled={guardando}>
                    Reenviar
                  </button>
                )}
              </div>
            ))}
          </div>
        )}
      </Seccion>
    </div>
  )
}
