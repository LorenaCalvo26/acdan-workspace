package com.acdan.sat.scripts

import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.IndexedColors
import org.apache.poi.xssf.usermodel.XSSFCellStyle
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.io.ByteArrayOutputStream
import java.time.YearMonth

/**
 * Excel mensual de un RFC para el paquete del despacho.
 *
 * Dos archivos por RFC (emitidas y recibidas) y, dentro de cada uno, una
 * pestaña por tipo de comprobante. **Cada tipo lleva sus propias columnas**:
 * una nómina no se explica con las columnas de una factura, y un complemento
 * de pago tampoco. Los tres formatos replican la exportación del panel.
 */
object CfdiExcel {

    /** Columnas de facturas y notas de crédito (mismo orden que el panel). */
    private val COLS_FACTURA = listOf(
        "Verificado", "Estado SAT", "Version", "Tipo",
        "Fecha Emision", "Fecha Timbrado", "EstadoPago", "FechaPago",
        "Serie", "Folio", "UUID", "UUID Relacion",
        "RFC Emisor", "Nombre Emisor", "LugarDeExpedicion",
        "RFC Receptor", "Nombre Receptor", "ResidenciaFiscal", "NumRegIdTrib",
        "UsoCFDI", "SubTotal", "Descuento", "Total IEPS",
        "IVA 16%", "Retenido IVA", "Retenido ISR", "ISH", "Total", "Importe Pagado",
        "Total Trasladados", "Total Retenidos", "Total LocalTrasladado", "Total LocalRetenido",
        "Moneda", "Tipo De Cambio", "FormaDePago", "Metodo de Pago", "Condiciones de Pago",
        "Conceptos",
        "IEPS 3%", "IEPS 6%", "IEPS 7%", "IEPS 8%", "IEPS 9%",
        "IEPS 26.5%", "IEPS 30%", "IEPS 53%", "IEPS 160%",
        "Archivo XML", "IVA 8%", "IEPS 30.4%", "IVA Ret 6%",
        "RegimenFiscalReceptor", "DomicilioFiscalReceptor",
        "Regimen Fiscal Emisor", "Exportacion", "Estado de descarga",
        "XML guardado", "PDF guardado"
    )

    /** Columnas del complemento de pago: datos del nodo Pago, no de factura. */
    private val COLS_PAGO = listOf(
        "Verificado", "Estado SAT", "Version", "TipoComprobante", "Fecha Emision",
        "Serie", "Folio", "UUID",
        "RFC Emisor", "Nombre Emisor", "RFC Receptor", "Nombre Receptor",
        "UsoCFDI", "FechaPago", "FormaDePagoP", "MonedaP", "Monto", "UUIDRel",
        "Num Operacion", "Cuenta Destino", "Cuenta Origen",
        "RfcEmisorCtaDestino", "RfcEmisorCtaOrigen", "NomBancoOrdExtranjero",
        "TipoCadPago", "CadPago", "Conceptos", "Archivo XML", "Total"
    )

    /** Columnas de nómina: encabezado del archivo de Nómina del SAT. */
    private val COLS_NOMINA = listOf(
        "Verificado ó Asoc.", "EstadoSAT", "FechaEmision", "Serie", "Folio", "UUID",
        "RFC Receptor", "NombreReceptor",
        "RegistroPatronal ", "TipoNomina ", "FechaPago ", "FechaInicialPago ", "FechaFinalPago ",
        "NumDiasPagados ", "TotalPercepciones ", "TotalDeducciones ", "TotalOtrosPagos ",
        "SubTotal", "Descuento", "ISR XML", "Total", "MetodoPago", "Regimen", "ArchivoXML",
        "Conceptos", "Version ", "Moneda", "TipoCambio",
        "ReceptorCurp ", "NumSeguridadSocial ", "FechaInicioRelLaboral ", "Antigüedad ",
        "TipoContratoTipoContrato", "Sindicalizado ", "TipoJornada ", "TipoRegimen ",
        "NumEmpleado ", "Departamento ", "Pueston ", "RiesgoPuesto ",
        "PeriodicidadPago ", "Banco ", "CuentaBancaria ",
        "SalarioBaseCotApor ", "SalarioDiarioIntegrado ", "ClaveEntFed ",
        "TotalSueldosPer", "TotalSeparacionIndemnizacionPer", "TotalJubilacionPensionRetiroPer",
        "TotalGravadoPercepcion ", "TotalExentoPercepcion",
        "TotalOtrasDeducciones ", "TotalImpuestosRetenidosDed"
    )

    private fun text(x: Map<*, *>, campos: Map<*, *>, vararg claves: String): String {
        for (k in claves) {
            val v = x[k] ?: campos[k]
            if (v != null && v.toString().isNotBlank()) return v.toString()
        }
        return ""
    }

    private fun x(item: Map<String, Any>): Map<*, *> = item["xmlDatos"] as? Map<*, *> ?: emptyMap<String, Any>()
    private fun c(item: Map<String, Any>): Map<*, *> = item["campos"] as? Map<*, *> ?: emptyMap<String, Any>()

    private fun conceptos(x: Map<*, *>): String {
        val lista = x["conceptos"] as? List<*> ?: return ""
        return lista.mapNotNull { k -> (k as? Map<*, *>)?.get("descripcion")?.toString()?.takeIf { it.isNotBlank() } }
            .joinToString(" | ")
    }

    /** dd/mm/aaaa, como lo captura el despacho. */
    private fun fechaCorta(s: String): String {
        val m = Regex("^(\\d{4})-(\\d{2})-(\\d{2})").find(s) ?: return s
        return "${m.groupValues[3]}/${m.groupValues[2]}/${m.groupValues[1]}"
    }

    /** Tipo de comprobante del CFDI: I, E, P, N o T. */
    fun tipoDe(item: Map<String, Any>): String {
        val t = text(x(item), c(item), "tipoComprobante", "TipoDeComprobante").uppercase()
        return if (t.isBlank()) "I" else t
    }

    private fun xmlDe(item: Map<String, Any>) =
        (item["folio"]?.toString() ?: "").let { if (it.isBlank()) "" else "$it.xml" }

    private fun filaFactura(item: Map<String, Any>, pago: Pair<String, String>?): Map<String, String> {
        val d = x(item); val k = c(item)
        val ieps = (d["iepsPorTasa"] as? Map<*, *>) ?: emptyMap<String, Any>()
        fun iepsT(t: String) = ieps[t]?.toString() ?: ""
        return linkedMapOf(
            "Verificado" to "",
            "Estado SAT" to text(d, k, "Estado del Comprobante"),
            "Version" to text(d, k, "versionCfdi"),
            "Tipo" to text(d, k, "clasificacion"),
            "Fecha Emision" to fechaCorta(text(d, k, "fecha", "Fecha de Emisión")),
            "Fecha Timbrado" to text(d, k, "fechaTimbrado"),
            "EstadoPago" to (pago?.first ?: ""),
            "FechaPago" to (pago?.second ?: ""),
            "Serie" to text(d, k, "serie"),
            "Folio" to text(d, k, "folioComercial"),
            "UUID" to (item["folio"]?.toString() ?: ""),
            "UUID Relacion" to text(d, k, "uuidRelacion"),
            "RFC Emisor" to text(d, k, "emisorRfc", "RFC Emisor"),
            "Nombre Emisor" to text(d, k, "emisorNombre"),
            "LugarDeExpedicion" to text(d, k, "lugarExpedicion"),
            "RFC Receptor" to text(d, k, "receptorRfc", "RFC Receptor"),
            "Nombre Receptor" to text(d, k, "receptorNombre"),
            "ResidenciaFiscal" to text(d, k, "receptorResidenciaFiscal"),
            "NumRegIdTrib" to text(d, k, "receptorNumRegIdTrib"),
            "UsoCFDI" to text(d, k, "usoCfdiDesc", "usoCfdi"),
            "SubTotal" to text(d, k, "subTotal"),
            "Descuento" to text(d, k, "descuento"),
            "Total IEPS" to text(d, k, "iepsTotal"),
            "IVA 16%" to text(d, k, "iva16"),
            "Retenido IVA" to text(d, k, "retIva"),
            "Retenido ISR" to text(d, k, "retIsr"),
            "ISH" to text(d, k, "ish"),
            "Total" to text(d, k, "total", "Total"),
            "Importe Pagado" to if (tipoDe(item) == "P") text(d, k, "pagoMonto") else "",
            "Total Trasladados" to text(d, k, "totalTrasladados"),
            "Total Retenidos" to text(d, k, "totalRetenidos"),
            "Total LocalTrasladado" to text(d, k, "totalLocalTrasladado"),
            "Total LocalRetenido" to text(d, k, "totalLocalRetenido"),
            "Moneda" to text(d, k, "moneda"),
            "Tipo De Cambio" to text(d, k, "tipoCambio"),
            "FormaDePago" to text(d, k, "formaPagoDesc", "formaPago"),
            "Metodo de Pago" to text(d, k, "metodoPagoDesc", "metodoPago"),
            "Condiciones de Pago" to text(d, k, "condicionPago"),
            "Conceptos" to conceptos(d),
            "IEPS 3%" to iepsT("3"), "IEPS 6%" to iepsT("6"), "IEPS 7%" to iepsT("7"),
            "IEPS 8%" to iepsT("8"), "IEPS 9%" to iepsT("9"),
            "IEPS 26.5%" to iepsT("26.5"), "IEPS 30%" to iepsT("30"),
            "IEPS 53%" to iepsT("53"), "IEPS 160%" to iepsT("160"),
            "Archivo XML" to xmlDe(item),
            "IVA 8%" to text(d, k, "iva8"), "IEPS 30.4%" to iepsT("30.4"),
            "IVA Ret 6%" to text(d, k, "ivaRet6"),
            "RegimenFiscalReceptor" to text(d, k, "receptorRegimenFiscalDesc", "receptorRegimenFiscal"),
            "DomicilioFiscalReceptor" to text(d, k, "receptorDomicilioFiscal"),
            "Regimen Fiscal Emisor" to text(d, k, "emisorRegimenFiscalDesc", "emisorRegimenFiscal"),
            "Exportacion" to text(d, k, "exportacionDesc", "exportacion"),
            "Estado de descarga" to (item["estadoDescarga"]?.toString() ?: ""),
            "XML guardado" to if (item["xmlGuardado"]?.toString() == "true") "Sí" else "No",
            "PDF guardado" to if (item["pdfGuardado"]?.toString() == "true") "Sí" else "No"
        )
    }

    private fun filaPago(item: Map<String, Any>): Map<String, String> {
        val d = x(item); val k = c(item)
        val rel = ((d["pagosRelacionados"] as? List<*>)?.firstOrNull() as? Map<*, *>) ?: emptyMap<String, Any>()
        return linkedMapOf(
            "Verificado" to "",
            "Estado SAT" to text(d, k, "Estado del Comprobante"),
            "Version" to text(d, k, "versionCfdi"),
            "TipoComprobante" to text(d, k, "tipoComprobante"),
            "Fecha Emision" to fechaCorta(text(d, k, "fecha", "Fecha de Emisión")),
            "Serie" to text(d, k, "serie"),
            "Folio" to text(d, k, "folioComercial"),
            "UUID" to (item["folio"]?.toString() ?: ""),
            "RFC Emisor" to text(d, k, "emisorRfc", "RFC Emisor"),
            "Nombre Emisor" to text(d, k, "emisorNombre"),
            "RFC Receptor" to text(d, k, "receptorRfc", "RFC Receptor"),
            "Nombre Receptor" to text(d, k, "receptorNombre"),
            "UsoCFDI" to text(d, k, "usoCfdiDesc", "usoCfdi"),
            "FechaPago" to (text(d, k, "pagoFecha").ifBlank { rel["FechaPago"]?.toString() ?: "" }),
            "FormaDePagoP" to text(d, k, "pagoForma"),
            "MonedaP" to text(d, k, "pagoMoneda"),
            "Monto" to text(d, k, "pagoMonto"),
            "UUIDRel" to (rel["IdDocumento"]?.toString()?.ifBlank { null } ?: text(d, k, "uuidRelacion")),
            "Num Operacion" to text(d, k, "pagoNumOperacion"),
            "Cuenta Destino" to text(d, k, "pagoCtaBeneficiario"),
            "Cuenta Origen" to text(d, k, "pagoCtaOrdenante"),
            "RfcEmisorCtaDestino" to text(d, k, "pagoRfcCtaBen"),
            "RfcEmisorCtaOrigen" to text(d, k, "pagoRfcCtaOrd"),
            "NomBancoOrdExtranjero" to text(d, k, "pagoBancoOrdExt"),
            "TipoCadPago" to "",
            "CadPago" to "",
            "Conceptos" to conceptos(d).ifBlank { "Pago" },
            "Archivo XML" to xmlDe(item),
            "Total" to text(d, k, "total", "Total")
        )
    }

    private fun filaNomina(item: Map<String, Any>): Map<String, String> {
        val d = x(item); val k = c(item)
        return linkedMapOf(
            "Verificado ó Asoc." to "",
            "EstadoSAT" to text(d, k, "Estado del Comprobante"),
            "FechaEmision" to fechaCorta(text(d, k, "fecha", "Fecha de Emisión")),
            "Serie" to text(d, k, "serie"),
            "Folio" to text(d, k, "folioComercial"),
            "UUID" to (item["folio"]?.toString() ?: ""),
            "RFC Receptor" to text(d, k, "receptorRfc", "RFC Receptor"),
            "NombreReceptor" to text(d, k, "receptorNombre"),
            "RegistroPatronal " to text(d, k, "nomRegistroPatronal"),
            "TipoNomina " to text(d, k, "nomTipoDesc", "tipoNomina"),
            "FechaPago " to text(d, k, "nomFechaPago"),
            "FechaInicialPago " to text(d, k, "nomFechaIni"),
            "FechaFinalPago " to text(d, k, "nomFechaFin"),
            "NumDiasPagados " to text(d, k, "nomDias"),
            "TotalPercepciones " to text(d, k, "nomTotalPer"),
            "TotalDeducciones " to text(d, k, "nomTotalDed"),
            "TotalOtrosPagos " to text(d, k, "nomTotalOtros"),
            "SubTotal" to text(d, k, "subTotal"),
            "Descuento" to text(d, k, "descuento"),
            "ISR XML" to text(d, k, "retIsr"),
            "Total" to text(d, k, "total", "Total"),
            "MetodoPago" to text(d, k, "metodoPago"),
            "Regimen" to text(d, k, "receptorRegimenFiscal"),
            "ArchivoXML" to xmlDe(item),
            "Conceptos" to conceptos(d).ifBlank { "Pago de nómina" },
            "Version " to text(d, k, "versionNomina"),
            "Moneda" to text(d, k, "moneda"),
            "TipoCambio" to text(d, k, "tipoCambio"),
            "ReceptorCurp " to text(d, k, "nomCurp"),
            "NumSeguridadSocial " to text(d, k, "nomNss"),
            "FechaInicioRelLaboral " to text(d, k, "nomFechaInicioRel"),
            "Antigüedad " to text(d, k, "nomAntiguedad"),
            "TipoContratoTipoContrato" to text(d, k, "nomTipoContrato"),
            "Sindicalizado " to text(d, k, "nomSindicalizado"),
            "TipoJornada " to text(d, k, "nomTipoJornada"),
            "TipoRegimen " to text(d, k, "nomTipoRegimen"),
            "NumEmpleado " to text(d, k, "nomNumEmpleado"),
            "Departamento " to text(d, k, "nomDepartamento"),
            "Pueston " to text(d, k, "nomPuesto"),
            "RiesgoPuesto " to text(d, k, "nomRiesgoPuesto"),
            "PeriodicidadPago " to text(d, k, "nomPeriodicidad"),
            "Banco " to text(d, k, "nomBanco"),
            "CuentaBancaria " to text(d, k, "nomCuenta"),
            "SalarioBaseCotApor " to text(d, k, "nomSalarioBase"),
            "SalarioDiarioIntegrado " to text(d, k, "nomSalarioDiario"),
            "ClaveEntFed " to text(d, k, "nomClaveEntFed"),
            "TotalSueldosPer" to text(d, k, "nomTotalSueldos"),
            "TotalSeparacionIndemnizacionPer" to text(d, k, "nomTotalSepInd"),
            "TotalJubilacionPensionRetiroPer" to text(d, k, "nomTotalJub"),
            "TotalGravadoPercepcion " to text(d, k, "nomTotalGravado"),
            "TotalExentoPercepcion" to text(d, k, "nomTotalExento"),
            "TotalOtrasDeducciones " to text(d, k, "nomTotalOtrasDed"),
            "TotalImpuestosRetenidosDed" to text(d, k, "nomTotalImpRet")
        )
    }

    /** Estado de pago por UUID, como lo calcula el panel. */
    private fun estadosDePago(items: List<Map<String, Any>>): Map<String, Pair<String, String>> {
        val pagos = mutableMapOf<String, MutableList<Map<*, *>>>()
        for (item in items) {
            if (tipoDe(item) != "P") continue
            val rel = (x(item)["pagosRelacionados"] as? List<*>) ?: continue
            for (r in rel) {
                val m = r as? Map<*, *> ?: continue
                val uuid = m["IdDocumento"]?.toString()?.uppercase() ?: continue
                pagos.getOrPut(uuid) { mutableListOf() }.add(m)
            }
        }
        val salida = mutableMapOf<String, Pair<String, String>>()
        for (item in items) {
            val uuid = item["folio"]?.toString()?.uppercase() ?: continue
            val metodo = (x(item)["metodoPago"]?.toString() ?: "").uppercase()
            when {
                metodo.contains("PUE") -> salida[uuid] = "" to ""
                metodo.contains("PPD") -> {
                    val lista = pagos[uuid]
                    if (lista.isNullOrEmpty()) salida[uuid] = "Pendiente" to ""
                    else {
                        val saldoCero = lista.any { it["SaldoCero"]?.toString() == "true" }
                        val fecha = lista.mapNotNull { it["FechaPago"]?.toString() }.sorted().lastOrNull() ?: ""
                        salida[uuid] = (if (saldoCero) "Pagada" else "Parcial") to fecha
                    }
                }
                else -> salida[uuid] = "" to ""
            }
        }
        return salida
    }

    private fun estiloCabecera(wb: XSSFWorkbook): XSSFCellStyle = wb.createCellStyle().apply {
        fillForegroundColor = IndexedColors.GREY_25_PERCENT.index
        fillPattern = FillPatternType.SOLID_FOREGROUND
        borderBottom = BorderStyle.THIN
        setFont(wb.createFont().apply { bold = true })
    }

    private fun hojaResumen(
        wb: XSSFWorkbook, rfc: String, periodo: YearMonth, vista: String,
        filas: List<Map<String, Any>>, cabecera: XSSFCellStyle
    ) {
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
        linea("")
        linea("Por tipo")
        val cab = hoja.createRow(n++)
        listOf("Tipo", "Comprobantes", "SubTotal", "Total").forEachIndexed { i, v ->
            cab.createCell(i).setCellValue(v); cab.getCell(i).cellStyle = cabecera
        }
        for ((tipo, nombre) in listOf("I" to "Facturas", "E" to "Notas de crédito", "P" to "Complementos de pago", "N" to "Nóminas", "T" to "Traslados")) {
            val delTipo = filas.filter { tipoDe(it) == tipo }
            if (delTipo.isEmpty()) continue
            fun suma(clave: String) = delTipo.sumOf { f ->
                (x(f)[clave]?.toString() ?: "0").replace(",", "").toDoubleOrNull() ?: 0.0
            }
            val r = hoja.createRow(n++)
            r.createCell(0).setCellValue(nombre)
            r.createCell(1).setCellValue(delTipo.size.toDouble())
            r.createCell(2).setCellValue(suma("subTotal"))
            r.createCell(3).setCellValue(suma("total"))
        }
        hoja.setColumnWidth(0, 26 * 256)
        hoja.setColumnWidth(1, 14 * 256)
        hoja.setColumnWidth(2, 16 * 256)
        hoja.setColumnWidth(3, 16 * 256)
    }

    private fun hoja(wb: XSSFWorkbook, nombre: String, columnas: List<String>, filas: List<Map<String, String>>, cabecera: XSSFCellStyle) {
        val hoja = wb.createSheet(nombre)
        val cab = hoja.createRow(0)
        columnas.forEachIndexed { i, c ->
            cab.createCell(i).setCellValue(c)
            cab.getCell(i).cellStyle = cabecera
        }
        filas.forEachIndexed { n, f ->
            val r = hoja.createRow(n + 1)
            columnas.forEachIndexed { i, c -> r.createCell(i).setCellValue(f[c] ?: "") }
        }
        columnas.indices.forEach { hoja.setColumnWidth(it, 18 * 256) }
        hoja.createFreezePane(0, 1)
    }

    /**
     * Excel de una vista (`emitidas` o `recibidas`), con una pestaña por tipo y
     * las columnas que corresponden a ese tipo. Null si la vista no tiene CFDI.
     */
    fun generarVista(rfc: String, periodo: YearMonth, items: List<Map<String, Any>>, vista: String): ByteArray? {
        val filas = items.filter {
            (it["vista"]?.toString() ?: "").ifBlank { "emitidas" }.equals(vista, ignoreCase = true)
        }
        if (filas.isEmpty()) return null

        val wb = XSSFWorkbook()
        val cabecera = estiloCabecera(wb)
        hojaResumen(wb, rfc, periodo, vista, filas, cabecera)

        val pagos = estadosDePago(filas)

        val facturas = filas.filter { tipoDe(it) in setOf("I", "E", "T") }
            .map { filaFactura(it, pagos[it["folio"]?.toString()?.uppercase()]) }
        val notas = filas.filter { tipoDe(it) == "E" }
            .map { filaFactura(it, pagos[it["folio"]?.toString()?.uppercase()]) }
        val soloFacturas = filas.filter { tipoDe(it) == "I" }
            .map { filaFactura(it, pagos[it["folio"]?.toString()?.uppercase()]) }
        val complementos = filas.filter { tipoDe(it) == "P" }.map { filaPago(it) }
        val nominas = filas.filter { tipoDe(it) == "N" }.map { filaNomina(it) }
        val traslados = filas.filter { tipoDe(it) == "T" }
            .map { filaFactura(it, pagos[it["folio"]?.toString()?.uppercase()]) }

        if (soloFacturas.isNotEmpty()) hoja(wb, "Facturas", COLS_FACTURA, soloFacturas, cabecera)
        if (notas.isNotEmpty()) hoja(wb, "Notas de crédito", COLS_FACTURA, notas, cabecera)
        if (complementos.isNotEmpty()) hoja(wb, "Complementos de pago", COLS_PAGO, complementos, cabecera)
        if (nominas.isNotEmpty()) hoja(wb, "Nóminas", COLS_NOMINA, nominas, cabecera)
        if (traslados.isNotEmpty()) hoja(wb, "Traslados", COLS_FACTURA, traslados, cabecera)

        val salida = ByteArrayOutputStream()
        wb.write(salida)
        wb.close()
        return salida.toByteArray()
    }
}
