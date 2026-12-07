package com.acdan.sat.scripts

import com.koupper.container.app
import com.koupper.os.env
import com.koupper.providers.aws.dynamo.DynamoClient

/**
 * A quién se le manda el paquete y con qué marca sale el correo.
 *
 * La cartera de clientes individuales es de ACDAN: ahí el aviso va a los
 * administradores. En una cartera de despacho, al correo del despacho.
 */
object PaqueteDestinos {
    private fun dynamo() = app.getInstance(DynamoClient::class)
    private fun despachosTable() = env("ACDAN_DESPACHOS", required = false, default = "ACDAN_DESPACHOS")
    private fun usuariosTable() = env("ACDAN_USERS", required = false, default = "ACDAN_USERS")

    fun para(despacho: String): List<String> =
        if (despacho == PaqueteDespacho.CLAVE_INDIVIDUALES) {
            runCatching { dynamo().scanItems(usuariosTable()) }.getOrDefault(emptyList())
                .filter { it["rol"]?.toString() == "ADMIN" && it["status"]?.toString() != "inactive" }
                .mapNotNull { it["email"]?.toString()?.takeIf { e -> e.isNotBlank() } }
        } else {
            runCatching { dynamo().getItem(despachosTable(), "pk", despacho) }.getOrNull()
                ?.get("email")?.toString()?.takeIf { it.isNotBlank() }?.let { listOf(it) }.orEmpty()
        }

    /** Nombre y logo con los que sale el correo. */
    fun marca(despacho: String): Pair<String, String> =
        if (despacho == PaqueteDespacho.CLAVE_INDIVIDUALES) {
            val avatar = runCatching { dynamo().scanItems(usuariosTable()) }.getOrDefault(emptyList())
                .firstOrNull { it["rol"]?.toString() == "ADMIN" && !it["avatarUrl"]?.toString().isNullOrBlank() }
                ?.get("avatarUrl")?.toString().orEmpty()
            val logo = if (avatar.isNotBlank() && BrandingStore.urlViva(avatar)) avatar
                       else env("ACDAN_LOGO_URL", required = false, default = "").ifBlank {
                           env("BRAND_LOGO_URL", required = false, default = "")
                       }
            "ACDAN Consultores" to logo
        } else {
            val d = runCatching { dynamo().getItem(despachosTable(), "pk", despacho) }.getOrNull()
            d?.get("nombre")?.toString().orEmpty() to d?.get("logoUrl")?.toString().orEmpty()
        }
}
