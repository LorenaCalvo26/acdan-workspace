/**
 * Logo de Pilli con una entrada suave una sola vez.
 *
 * Usa el logo oficial en SVG: se ve nítido en cualquier tamaño y pesa 1 KB.
 * Antes se reproducía un GIF de 1.8 MB con el logo anterior, así que la marca
 * cambiaba a media animación.
 */
export default function LogoAnimado({ tamano = 'w-20 h-20' }: { tamano?: string }) {
  return (
    <img
      src="/pilli-logo.svg"
      alt="Pilli"
      className={`${tamano} mx-auto logo-entrada drop-shadow-lg`}
    />
  )
}
