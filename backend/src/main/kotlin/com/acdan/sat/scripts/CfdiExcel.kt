package com.acdan.sat.scripts

import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.xssf.usermodel.XSSFCellStyle
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.IndexedColors
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.io.ByteArrayOutputStream
import java.time.YearMonth

/**
 * Excel mensual de un RFC para el paquete del despacho.
 *
 * Se arman **dos archivos**, uno por vista, y dentro de cada uno una pestaña
 * por tipo de comprobante:
 *
 *   emitidas.xlsx   →  Resumen · Facturas · Notas de crédito · Complementos de pago · Nóminas
 *   recibidas.xlsx  →  las mismas pestañas
 *
 * Así el contador no recibe facturas, notas y nóminas revueltas en una sola
 * hoja. Las pestañas sin movimientos no se crean, para no abrir hojas vacías.
 */
object CfdiExcel {

    private val COLUMNAS = listOf(
        "Verificado", "Estado SAT", "Version", "Tipo",
        "Fecha Emision", "Fecha Timbrado", "EstadoPago", "FechaPago",
        "Serie", "Folio", "UUID", "UUID Relacion",
        "RFC Emisor", "Nombre Emisor", "RFC Receptor", "Nombre Receptor",
        "UsoCFDI", "SubTotal", "Descuento", "IVA 16%", "Retenido IVA", "Retenido ISR",
        "Total", "Moneda", "Tipo De Cambio", "FormaDePago", "Metodo de Pago",
        "RegimenFiscalReceptor", "Conceptos", "Archivo XML"
    )

    /** Los cuatro grupos que pide el despacho, en el orden en que los abre. */
    private val TIPOS = listOf(
        "I" to "Facturas",
        "E" to "Notas de crédito",
        "P" to "Complementos de pago",
        "N" to "Nóminas",
        "T" to "Traslados"
    )

    private fun texto(x: Map<*, *>, campos: Map<*, *>, vararg claves: String): String {
        for (k in claves) {
            val v = x[k] ?: campos[k]
            if (v != null && v.toString().isNotBlank()) return v.toString()
        }
        return ""
    }

    private fun conceptos(x: Map<*, *>): String {
        val lista = x["conceptos"] as? List<*> ?: return ""
        return lista.mapNotNull { c ->
            (c as? Map<*, *>)?.get("descripcion")?.toString()?.takeIf { it.isNotBlank() }
        }.joinToString(" | ")
    }

    /** Tipo de comprobante del CFDI: I, E, P, N o T. */
    private fun tipoDe(item: Map<String, Any>): String {
        val x = item["xmlDatos"] as? Map<*, *> ?: emptyMap<String, Any>()
        val campos = item["campos"] as? Map<*, *> ?: emptyMap<String, Any>()
        val t = texto(x, campos, "tipoComprobante", "TipoDeComprobante").uppercase()
        return if (t.isBlank()) "I" else t
    }

    private fun cabeceraEstilo(wb: XSSFWorkbook): XSSFCellStyle = wb.createCellStyle().apply {
        fillForegroundColor = IndexedColors.GREY_25_PERCENT.index
        fillPattern = FillPatternType.SOLID_FOREGROUND
        borderBottom = BorderStyle.THIN
        setFont(wb.createFont().apply { bold = true })
    }

    private fun hojaResumen(wb: XSSFWorkbook, rfc: String, periodo: YearMonth, vista: String, filas: List<Map<String, Any>>, cabecera: XSSFCellStyle) {
        val hoja = wb.createSheet("Resumen")
        var n = 0

        fun linea(a: Any?, b: Any? = null) {
            val r = hoja.createRow(n++)
            r.createCell(0).setCellValue(a?.toString() ?: "")
            if (b != null) r.createCell(1).setCellValue(b.toString())
        }

        val titulo = if (vista.equals("recibidas", true)) "Recibidas" else "Emitidas"
        linea("CFDI Pilli · $titulo")
        linea("")
        linea("RFC", rfc)
        linea("Periodo", periodo.toString())
        linea("Comprobantes", filas.size)

        // Desglose por tipo, que es lo que revisa el contador.
        linea("")
        linea("Por tipo")
        val cab = hoja.createRow(n++)
        listOf("Tipo", "Comprobantes", "SubTotal", "Total").forEachIndexed { i, v ->
            cab.createCell(i).setCellValue(v)
            cab.getCell(i).cellStyle = cabecera
        }
        for ((tipo, nombre) in TIPOS) {
            val delTipo = filas.filter { tipoDe(it) == tipo }
            if (delTipo.isEmpty()) continue
            fun num(clave: String) = delTipo.sumOf { f ->
                val x = f["xmlDatos"] as? Map<*, *> ?: emptyMap<String, Any>()
                (x[clave]?.toString() ?: "0").replace(",", "").toDoubleOrNull() ?: 0.0
            }
            val r = hoja.createRow(n++)
            r.createCell(0).setCellValue(nombre)
            r.createCell(1).setCellValue(delTipo.size.toDouble())
            r.createCell(2).setCellValue(num("subTotal"))
            r.createCell(3).setCellValue(num("total"))
        }

        hoja.setColumnWidth(0, 24 * 256)
        hoja.setColumnWidth(1, 14 * 256)
        hoja.setColumnWidth(2, 16 * 256)
        hoja.setColumnWidth(3, 16 * 256)
    }

    private fun hojaTipo(wb: XSSFWorkbook, nombre: String, filas: List<Map<String, Any>>, cabecera: XSSFCellStyle) {
        val hoja = wb.createSheet(nombre)
        val cab = hoja.createRow(0)
        COLUMNAS.forEachIndexed { i, c ->
            cab.createCell(i).setCellValue(c)
            cab.getCell(i).cellStyle = cabecera
        }
        filas.forEachIndexed { n, item ->
            val x = item["xmlDatos"] as? Map<*, *> ?: emptyMap<String, Any>()
            val campos = item["campos"] as? Map<*, *> ?: emptyMap<String, Any>()
            val r = hoja.createRow(n + 1)
            val valores = listOf(
                "",
                texto(x, campos, "Estado del Comprobante"),
                texto(x, campos, "versionCfdi"),
                texto(x, campos, "clasificacion"),
                texto(x, campos, "fecha", "Fecha de Emisión"),
                texto(x, campos, "fechaTimbrado"),
                texto(x, campos, "estadoPago"),
                texto(x, campos, "fechaPago"),
                texto(x, campos, "serie"),
                texto(x, campos, "folioComercial"),
                item["folio"]?.toString() ?: "",
                texto(x, campos, "uuidRelacion"),
                texto(x, campos, "emisorRfc", "RFC Emisor"),
                texto(x, campos, "emisorNombre"),
                texto(x, campos, "receptorRfc", "RFC Receptor"),
                texto(x, campos, "receptorNombre"),
                texto(x, campos, "usoCfdiDesc", "usoCfdi"),
                texto(x, campos, "subTotal"),
                texto(x, campos, "descuento"),
                texto(x, campos, "iva16"),
                texto(x, campos, "retIva"),
                texto(x, campos, "retIsr"),
                texto(x, campos, "total", "Total"),
                texto(x, campos, "moneda"),
                texto(x, campos, "tipoCambio"),
                texto(x, campos, "formaPagoDesc", "formaPago"),
                texto(x, campos, "metodoPagoDesc", "metodoPago"),
                texto(x, campos, "receptorRegimenFiscalDesc", "receptorRegimenFiscal"),
                conceptos(x),
                (item["folio"]?.toString() ?: "").let { if (it.isBlank()) "" else "$it.xml" }
            )
            valores.forEachIndexed { i, v -> r.createCell(i).setCellValue(v) }
        }
        COLUMNAS.indices.forEach { hoja.setColumnWidth(it, 18 * 256) }
        hoja.createFreezePane(0, 1)
    }

    /**
     * Excel de una vista (`emitidas` o `recibidas`) con una pestaña por tipo.
     * Devuelve null si esa vista no tiene comprobantes en el periodo.
     */
    fun generarVista(rfc: String, periodo: YearMonth, items: List<Map<String, Any>>, vista: String): ByteArray? {
        val filas = items.filter {
            (it["vista"]?.toString() ?: "").ifBlank { "emitidas" }.equals(vista, ignoreCase = true)
        }
        if (filas.isEmpty()) return null

        val wb = XSSFWorkbook()
        val cabecera = cabeceraEstilo(wb)
        hojaResumen(wb, rfc, periodo, vista, filas, cabecera)

        for ((tipo, nombre) in TIPOS) {
            val delTipo = filas.filter { tipoDe(it) == tipo }
            if (delTipo.isEmpty()) continue
            hojaTipo(wb, nombre, delTipo, cabecera)
        }

        val salida = ByteArrayOutputStream()
        wb.write(salida)
        wb.close()
        return salida.toByteArray()
    }
}
