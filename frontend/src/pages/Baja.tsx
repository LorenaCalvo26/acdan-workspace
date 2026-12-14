import { useEffect, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { api } from '../lib/api'
import { Spinner } from '../components/ui'

/**
 * Baja de prospectos.
 *
 * Llega desde la liga del correo de tarifas (`/baja?t=…`). No pide sesión:
 * el token del enlace es el secreto. Se confirma con una pantalla simple.
 */
export default function Baja() {
  const [params] = useSearchParams()
  const t = params.get('t') || ''
  const [estado, setEstado] = useState<'cargando' | 'listo' | 'error'>('cargando')
  const [mensaje, setMensaje] = useState('')

  useEffect(() => {
    if (!t) { setEstado('error'); setMensaje('Falta el identificador de la baja.'); return }
    ;(async () => {
      try {
        const r: any = await api('/prospectos/baja', {
          method: 'POST',
          body: JSON.stringify({ t })
        })
        if (r?.ok) { setEstado('listo'); setMensaje(r.mensaje || 'Quedaste dado de baja.') }
        else { setEstado('error'); setMensaje('El enlace ya no es válido o ya se usó.') }
      } catch {
        setEstado('error'); setMensaje('No se pudo procesar la baja. Intenta de nuevo.')
      }
    })()
  }, [t])

  return (
    <div className="min-h-screen bg-hueso/40 flex items-center justify-center px-4 py-10">
      <div className="card p-8 max-w-md w-full text-center">
        <img src="/pilli-logo.svg" alt="Pilli" className="w-14 h-14 mx-auto mb-4" />
        {estado === 'cargando' && (
          <div className="flex items-center justify-center gap-2 text-sm text-marino/60">
            <Spinner small /> Procesando…
          </div>
        )}
        {estado !== 'cargando' && (
          <>
            <h1 className="font-pilli text-2xl font-extrabold text-marino">
              {estado === 'listo' ? 'Listo' : 'No se pudo'}
            </h1>
            <p className="text-sm text-marino/65 mt-2">{mensaje}</p>
            <Link to="/" className="inline-block mt-6 text-sm font-semibold text-dorado hover:underline">
              Ir a Pilli Contable
            </Link>
          </>
        )}
      </div>
    </div>
  )
}
