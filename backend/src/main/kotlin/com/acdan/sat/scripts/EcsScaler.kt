package com.acdan.sat.scripts

import com.koupper.os.env
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.ecs.EcsClient
import software.amazon.awssdk.services.ecs.model.AssignPublicIp
import software.amazon.awssdk.services.ecs.model.AwsVpcConfiguration
import software.amazon.awssdk.services.ecs.model.CapacityProviderStrategyItem
import software.amazon.awssdk.services.ecs.model.DescribeTasksRequest
import software.amazon.awssdk.services.ecs.model.DesiredStatus
import software.amazon.awssdk.services.ecs.model.LaunchType
import software.amazon.awssdk.services.ecs.model.ListTasksRequest
import software.amazon.awssdk.services.ecs.model.NetworkConfiguration
import software.amazon.awssdk.services.ecs.model.RunTaskRequest
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest
import software.amazon.awssdk.services.sqs.model.QueueAttributeName

/**
 * Enciende un worker Fargate Spot on-demand (ECS RunTask) cuando la API encola
 * un job. El worker consume SQS, se apaga solo al quedar sin trabajo y no hay
 * servicio ni ALB encendido 24/7. Solo actúa en el API Lambda (ROLE=api); el
 * worker y el servidor local nunca se auto-lanzan.
 *
 * Un detalle que costó caro: ECS sigue listando una tarea como "RUNNING" unos
 * segundos después de que el contenedor terminó. Contarla como viva deja
 * mensajes en la cola sin nadie que los tome, así que aquí se confirma el
 * estado real antes de decidir.
 */
object EcsScaler {
    @Volatile
    private var ecs: EcsClient? = null

    @Volatile
    private var sqs: SqsClient? = null

    private fun client(): EcsClient = ecs ?: synchronized(this) {
        ecs ?: EcsClient.builder()
            .region(Region.of(env("AWS_REGION", required = false, default = "us-east-2")))
            .build()
            .also { ecs = it }
    }

    private fun sqsClient(): SqsClient = sqs ?: synchronized(this) {
        sqs ?: SqsClient.builder()
            .region(Region.of(env("AWS_REGION", required = false, default = "us-east-2")))
            .build()
            .also { sqs = it }
    }

    private fun cluster() = env("ECS_CLUSTER", required = false, default = "acdan-sat")
    private fun taskDefinition() = env("ECS_TASK_DEFINITION", required = false, default = "acdan-sat-worker-ondemand")

    /** Estados en los que la tarea todavía puede tomar trabajo. */
    private val VIVOS = setOf("PROVISIONING", "PENDING", "ACTIVATING", "RUNNING")

    /** Cuántas tareas están de verdad vivas (no solo "listadas"). */
    fun workersVivos(): Int = runCatching {
        val arns = client().listTasks(
            ListTasksRequest.builder()
                .cluster(cluster())
                .family(taskDefinition())
                .desiredStatus(DesiredStatus.RUNNING)
                .build()
        ).taskArns()
        if (arns.isEmpty()) return 0
        client().describeTasks(
            DescribeTasksRequest.builder().cluster(cluster()).tasks(arns).build()
        ).tasks().count { it.lastStatus() in VIVOS }
    }.getOrDefault(0)

    /** Mensajes esperando en la cola (visibles). */
    fun pendientesEnCola(): Int = runCatching {
        val url = env("KQ_SQS_QUEUE_URL", required = false, default = "")
        if (url.isBlank()) return 0
        val attrs = sqsClient().getQueueAttributes(
            GetQueueAttributesRequest.builder()
                .queueUrl(url)
                .attributeNames(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES)
                .build()
        ).attributes()
        attrs[QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES]?.toIntOrNull() ?: 0
    }.getOrDefault(0)

    fun ensureWorker() {
        if (env("ROLE", required = false, default = "all") != "api") return

        val subnets = env("ECS_SUBNETS", required = false, default = "")
            .split(",").map { it.trim() }.filter { it.isNotBlank() }
        val securityGroups = env("ECS_SECURITY_GROUPS", required = false, default = "")
            .split(",").map { it.trim() }.filter { it.isNotBlank() }
        if (subnets.isEmpty() || securityGroups.isEmpty()) {
            println("[ecs] ECS_SUBNETS/ECS_SECURITY_GROUPS vacíos; no se lanza worker")
            return
        }

        runCatching {
            val activos = workersVivos()
            if (activos > 0) {
                println("[ecs] worker ya corriendo ($activos); no se duplica")
                return@runCatching
            }

            val red = NetworkConfiguration.builder()
                .awsvpcConfiguration(
                    AwsVpcConfiguration.builder()
                        .subnets(subnets)
                        .securityGroups(securityGroups)
                        .assignPublicIp(AssignPublicIp.ENABLED)
                        .build()
                )
                .build()

            // Primero Spot, que es tres veces más barato. Cuando AWS no tiene
            // capacidad sobrante responde sin tareas: ahí se reintenta con
            // Fargate normal, que cuesta centavos más pero siempre arranca.
            var respuesta = client().runTask(
                RunTaskRequest.builder()
                    .cluster(cluster())
                    .taskDefinition(taskDefinition())
                    .count(1)
                    .capacityProviderStrategy(
                        CapacityProviderStrategyItem.builder()
                            .capacityProvider("FARGATE_SPOT")
                            .weight(1)
                            .build()
                    )
                    .networkConfiguration(red)
                    .build()
            )

            if (respuesta.tasks().isEmpty()) {
                println("[ecs] sin capacidad Spot (${respuesta.failures()}); se reintenta con Fargate normal")
                respuesta = client().runTask(
                    RunTaskRequest.builder()
                        .cluster(cluster())
                        .taskDefinition(taskDefinition())
                        .count(1)
                        .launchType(LaunchType.FARGATE)
                        .networkConfiguration(red)
                        .build()
                )
            }

            println("[ecs] worker lanzado: ${respuesta.tasks().map { it.taskArn() }} failures=${respuesta.failures()}")
        }.onFailure {
            println("[ecs] no se pudo lanzar worker: ${it.message}")
        }
    }

    /**
     * Red de seguridad del programador: si quedan mensajes en la cola y no hay
     * worker vivo, lo enciende. Se llama en cada tick, aunque no se haya
     * encolado nada nuevo: así ningún mensaje se queda huérfano.
     */
    fun asegurarColaAtendida(): Int {
        val pendientes = pendientesEnCola()
        if (pendientes <= 0) return 0
        if (workersVivos() > 0) return pendientes
        println("[ecs] cola con $pendientes mensaje(s) y sin worker: se enciende uno")
        ensureWorker()
        return pendientes
    }
}
