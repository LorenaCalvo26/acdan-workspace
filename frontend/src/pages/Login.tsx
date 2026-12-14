import { useState } from 'react'
import { Link, Navigate, useLocation, useNavigate } from 'react-router-dom'
import { useAuth } from '../lib/auth'
import { CONTACTO, waLink } from '../lib/contacto'
import { CamposObligatorios, Spinner, Alert } from '../components/ui'
import LogoAnimado from '../components/LogoAnimado'

export default function Login() {
  const { user, listo, login } = useAuth()
  const nav = useNavigate()
  const loc = useLocation() as any
  const from = loc.state?.from || '/resumen'

  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [cargando, setCargando] = useState(false)

  if (listo && user) return <Navigate to={from} replace />

  async function entrar(e: React.FormEvent) {
    e.preventDefault()
    setCargando(true); setError(null)
    try {
      const r = await login(email, password)
      if (!r.ok) { setError(r.error || 'No se pudo iniciar sesión.'); return }
      nav(from, { replace: true })
    } finally {
      setCargando(false)
    }
  }

  return (
    <div className="min-h-screen grid place-items-center px-4 py-10">
      <div className="w-full max-w-md">
        <Link to="/" className="inline-block text-xs font-semibold text-marino/55 hover:text-marino transition-colors mb-5">
          ← Volver
        </Link>
        <div className="text-center mb-6">
          <LogoAnimado />
          <div className="font-pilli font-extrabold text-2xl mt-3 leading-none text-marino">
            Pilli <span className="text-dorado">Contable</span>
          </div>
        </div>

        <div className="relative isolate">
          <div aria-hidden="true" className="tech-spectrum tech-glow absolute -inset-6 -z-10 rounded-[3rem]" />
          <form onSubmit={entrar} className="card p-6 grid gap-4">
          <div>
            <h1 className="text-xl font-extrabold tracking-tight text-marino font-pilli">Iniciar sesión</h1>
            <p className="text-sm text-marino/55 mt-1">Al entrar irás directo al resumen fiscal principal.</p>
          </div>
          <CamposObligatorios />

          <div>
            <label className="label">Correo *</label>
            <input className="input" type="email" value={email} onChange={e => setEmail(e.target.value)} autoComplete="username" placeholder="tu@correo.mx" />
          </div>

          <div>
            <label className="label">Contraseña *</label>
            <input className="input" type="password" value={password} onChange={e => setPassword(e.target.value)} autoComplete="current-password" placeholder="Tu contraseña" />
          </div>

          {error && <Alert variant="danger" titulo="No pudimos iniciar sesión">{error}</Alert>}

          <button className="btn-gold" disabled={cargando}>
            {cargando ? <><Spinner small /> Entrando…</> : 'Entrar al dashboard'}
          </button>

          <p className="text-[11px] text-marino/40">
            Tu cuenta la crea el administrador de la plataforma.
          </p>
        </form>
        </div>
      </div>
      <footer className="w-full max-w-2xl mx-auto mt-8 pt-5 border-t border-line/70 text-center">
        <div className="flex flex-col items-center gap-0.5 text-xs text-marino/50 sm:flex-row sm:flex-wrap sm:justify-center sm:gap-x-2.5 sm:gap-y-1">
          <a
            className="whitespace-nowrap hover:text-marino transition-colors"
            href="https://acdanconsultores.com.mx"
            target="_blank"
            rel="noreferrer"
          >
            ACDAN Consultores
          </a>
          <span className="hidden sm:inline text-marino/25">·</span>
          <a
            className="whitespace-nowrap hover:text-marino transition-colors"
            href={`mailto:${CONTACTO.email}`}
          >
            {CONTACTO.email}
          </a>
          <span className="hidden sm:inline text-marino/25">·</span>
          <a
            className="whitespace-nowrap hover:text-marino transition-colors"
            href={waLink()}
            target="_blank"
            rel="noreferrer"
          >
            WhatsApp {CONTACTO.telefonoVisible}
          </a>
        </div>

        <div className="flex items-center justify-center gap-3 flex-wrap mt-2 text-[11px] text-marino/35">
          <Link to="/privacidad" className="hover:text-marino transition-colors">
            Aviso de privacidad
          </Link>
          <span>·</span>
          <span className="flex items-center gap-1.5">
            Powered by
            <a
              href="https://igly.mx"
              target="_blank"
              rel="noreferrer"
              className="opacity-70 hover:opacity-100 transition-opacity"
              aria-label="Igly Technologies"
            >
              <img src="/igly.svg" alt="Igly" className="h-5 w-auto" />
            </a>
            · México
          </span>
        </div>
      </footer>

    </div>
  )
}
