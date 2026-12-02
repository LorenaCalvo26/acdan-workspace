package com.acdan.sat.scripts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.koupper.os.env
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.ssm.SsmClient
import software.amazon.awssdk.services.ssm.model.GetParameterRequest
import software.amazon.awssdk.services.ssm.model.ParameterType
import software.amazon.awssdk.services.ssm.model.PutParameterRequest

/**
 * Configuración de la carga masiva.
 *
 * `copiaEmail`: el buzón del equipo que recibe una copia de cada correo de
 * bienvenida que se manda al contribuyente. Sirve para comprobar que salió.
 * Se guarda una vez en Configuración y ya no se escribe en cada carga.
 */
object CargaConfigStore {
    private const val PARAM = "/acdan/config/carga"

    data class Config(val copiaEmail: String = "")

    private val mapper = jacksonObjectMapper()

    private val client: SsmClient by lazy {
        val region = env(
            "AWS_REGION",
            required = false,
            default = env("DYNAMO_REGION", required = false, default = "us-east-2")
        )
        SsmClient.builder().region(Region.of(region)).build()
    }

    fun leer(): Config = runCatching {
        val respuesta = client.getParameter(GetParameterRequest.builder().name(PARAM).build())
        val nodo = mapper.readTree(respuesta.parameter().value())
        Config(copiaEmail = nodo.path("copiaEmail").asText("").trim())
    }.getOrDefault(Config())

    fun guardar(copiaEmail: String): Config {
        val limpio = copiaEmail.trim().lowercase()
        val valor = mapper.writeValueAsString(Config(copiaEmail = limpio))
        client.putParameter(
            PutParameterRequest.builder()
                .name(PARAM)
                .value(valor)
                .type(ParameterType.STRING)
                .overwrite(true)
                .build()
        )
        return Config(copiaEmail = limpio)
    }
}
