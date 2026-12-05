package com.example.fees

import com.example.fees.adapters.charge.FakeFeeProvider
import com.example.fees.api.TransactionFeeRoutes
import com.example.fees.domain.FeePolicyRegistry
import com.example.fees.domain.MobileTopUpFiatPolicy
import com.example.fees.infra.AppConfig
import com.example.fees.infra.RestateFeeSubmission
import com.example.fees.workflow.FeeCalculatorService
import com.example.fees.workflow.FeeChargeObject
import com.example.fees.workflow.FeeLedgerObject
import com.example.fees.workflow.FeeWorkflow
import dev.restate.sdk.http.vertx.RestateHttpServer
import dev.restate.sdk.kotlin.endpoint.endpoint
import org.http4k.client.JavaHttpClient
import org.http4k.filter.ClientFilters
import org.http4k.core.Uri
import org.http4k.core.then
import org.http4k.server.Jetty
import org.http4k.server.asServer

fun main() {
    val config = AppConfig.fromEnv()

    // Durable side: Restate calls these components on the SDK port.
    val registry = FeePolicyRegistry(listOf(MobileTopUpFiatPolicy))
    RestateHttpServer.listen(
        endpoint {
            bind(FeeCalculatorService(registry))
            bind(FeeChargeObject(FakeFeeProvider()))
            bind(FeeLedgerObject())
            bind(FeeWorkflow()) { it.workflowRetention(java.time.Duration.ofDays(7)) }
        },
        config.sdkPort,
    )

    // Public side: the challenge route, which talks to Restate through its ingress.
    val ingress = ClientFilters.SetBaseUriFrom(Uri.of(config.ingressUrl)).then(JavaHttpClient())
    val submission = RestateFeeSubmission(ingress, config.waitBudget)
    TransactionFeeRoutes(submission).handler.asServer(Jetty(config.apiPort)).start()
    println("Fee API on :${config.apiPort}, Restate endpoint on :${config.sdkPort}, ingress ${config.ingressUrl}")
}
