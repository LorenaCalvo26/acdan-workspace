package com.acdan.sat.scripts

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Reglas de la programación mensual de Pilli.
 *
 * La fecha que elige el contador es la **próxima corrida**; después de un
 * éxito se repite el mismo día de cada mes a la misma hora. Si el mes no
 * tiene ese día (31 en febrero, por ejemplo) se usa el último día del mes,
 * pero se conserva el día original para los meses siguientes.
 */
object Programacion {

    val zona: ZoneId = ZoneId.of("America/Mexico_City")
    const val HORA_DEFAULT = "08:00"

    private val entradaHora = DateTimeFormatter.ofPattern("H:mm")
    private val salidaHora = DateTimeFormatter.ofPattern("HH:mm")

    /** Normaliza "8:00", "08:00" o "08:00:00" a "HH:mm". */
    fun normalizarHora(hora: String): String {
        val raw = hora.trim()
        if (raw.isBlank()) return HORA_DEFAULT
        return runCatching { LocalTime.parse(raw, entradaHora).format(salidaHora) }
            .recoverCatching { LocalTime.parse(raw).format(salidaHora) }
            .getOrElse { throw IllegalArgumentException("HORA_INVALIDA") }
    }

    /** Convierte fecha `YYYY-MM-DD` + hora local de México a un instante UTC. */
    /**
     * Fecha en cualquiera de los formatos que llegan del Excel: ISO
     * (`2026-12-03`), con hora (`2026-12-03 00:00:00`) o dd/MM/aaaa
     * (`03/12/2026`, también con hora). Un solo lugar decide, para que la
     * validación y el cálculo del día no se contradigan.
     */
    private val MESES = mapOf(
        "enero" to 1, "febrero" to 2, "marzo" to 3, "abril" to 4, "mayo" to 5, "junio" to 6,
        "julio" to 7, "agosto" to 8, "septiembre" to 9, "setiembre" to 9, "octubre" to 10,
        "noviembre" to 11, "diciembre" to 12,
        "ene" to 1, "feb" to 2, "mar" to 3, "abr" to 4, "may" to 5, "jun" to 6,
        "jul" to 7, "ago" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dic" to 12
    )

    /**
     * Fecha en los formatos que la gente captura en Excel: ISO con o sin hora,
     * dd/mm/aaaa (también con guiones o puntos), año de dos dígitos,
     * "3 de diciembre de 2026" y el número de serie de Excel.
     *
     * Si nada coincide, el error incluye el valor recibido: así el reporte de
     * la carga dice exactamente qué corregir.
     */
    fun parseDia(fecha: String): LocalDate {
        val raw = fecha.trim()
        if (raw.isBlank()) throw IllegalArgumentException("FECHA_REQUERIDA")

        runCatching { LocalDate.parse(raw) }.getOrNull()?.let { return it }
        runCatching { LocalDate.parse(raw.take(10)) }.getOrNull()?.let { return it }

        val iso = Regex("^(\\d{4})-(\\d{1,2})-(\\d{1,2})").find(raw)
        if (iso != null) {
            return runCatching {
                LocalDate.of(iso.groupValues[1].toInt(), iso.groupValues[2].toInt(), iso.groupValues[3].toInt())
            }.getOrElse { throw IllegalArgumentException("FECHA_INVALIDA:$raw") }
        }

        val dmy = Regex("^(\\d{1,2})[/.\\-](\\d{1,2})[/.\\-](\\d{2,4})").find(raw)
        if (dmy != null) {
            val anio = dmy.groupValues[3].let { if (it.length == 2) 2000 + it.toInt() else it.toInt() }
            return runCatching {
                LocalDate.of(anio, dmy.groupValues[2].toInt(), dmy.groupValues[1].toInt())
            }.getOrElse { throw IllegalArgumentException("FECHA_INVALIDA:$raw") }
        }

        val texto = Regex("^(\\d{1,2})\\s*(?:de\\s+)?([a-zA-ZáéíóúñÁÉÍÓÚÑ]+)\\.?\\s*(?:de\\s+)?(\\d{4})")
            .find(raw)
        if (texto != null) {
            val mes = MESES[texto.groupValues[2].lowercase()?.trim()]
            if (mes != null) {
                return runCatching {
                    LocalDate.of(texto.groupValues[3].toInt(), mes, texto.groupValues[1].toInt())
                }.getOrElse { throw IllegalArgumentException("FECHA_INVALIDA:$raw") }
            }
        }

        // Número de serie de Excel capturado como texto.
        if (Regex("^\\d{4,6}$").matches(raw)) {
            val base = LocalDate.of(1899, 12, 30)
            return runCatching { base.plusDays(raw.toLong()) }
                .getOrElse { throw IllegalArgumentException("FECHA_INVALIDA:$raw") }
        }

        throw IllegalArgumentException("FECHA_INVALIDA:$raw")
    }

    fun parseFechaHora(fecha: String, hora: String): Instant {
        val dia = parseDia(fecha)
        val time = runCatching { LocalTime.parse(normalizarHora(hora), salidaHora) }
            .getOrElse { throw IllegalArgumentException("HORA_INVALIDA") }
        return dia.atTime(time).atZone(zona).toInstant()
    }

    fun diaDe(fecha: String): Int = parseDia(fecha).dayOfMonth

    /**
     * Siguiente ocurrencia mensual estrictamente posterior a [desde].
     * Se usa después de un job exitoso, para no volver a programar el mismo día.
     */
    fun siguienteMensual(desde: Instant, dia: Int, hora: String): Instant {
        val time = runCatching { LocalTime.parse(normalizarHora(hora), salidaHora) }
            .getOrDefault(LocalTime.of(8, 0))
        val diaOriginal = dia.coerceIn(1, 31)
        var mes = YearMonth.from(desde.atZone(zona))

        fun ocurrencia(m: YearMonth): Instant {
            val diaReal = diaOriginal.coerceAtMost(m.lengthOfMonth())
            return m.atDay(diaReal).atTime(time).atZone(zona).toInstant()
        }

        var candidato = ocurrencia(mes)
        if (!candidato.isAfter(desde)) {
            mes = mes.plusMonths(1)
            candidato = ocurrencia(mes)
        }
        return candidato
    }

    /** Fecha local (México) de un instante, en formato `YYYY-MM-DD`. */
    fun fechaLocal(instant: Instant): String = instant.atZone(zona).toLocalDate().toString()

    /** Hora local (México) de un instante, en formato `HH:mm`. */
    fun horaLocal(instant: Instant): String = instant.atZone(zona).toLocalTime().format(salidaHora)
}
